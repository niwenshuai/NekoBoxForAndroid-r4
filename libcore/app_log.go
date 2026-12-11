package libcore

import (
	"bufio"
	"bytes"
	"errors"
	"fmt"
	"io"
	"log"
	"os"
	"sync"
	"sync/atomic"

	sblog "github.com/sagernet/sing-box/log"
	"golang.org/x/sys/unix"
)

const (
	minLogSizeKB = 50
	maxLogSizeKB = 8 * 1024
	maxLogRecord = 16 * 1024
)

var (
	appLog          *boundedLog
	appLogThreshold atomic.Uint32
)

type boundedLog struct {
	access sync.Mutex
	file   *os.File
	limit  int64
}

func initAppLog(path string, limitKB, setting int32) {
	if appLog != nil {
		_ = NekoLogConfigure(limitKB, setting)
		return
	}
	file, err := os.OpenFile(path, os.O_RDWR|os.O_APPEND|os.O_CREATE, 0600)
	if err != nil {
		log.Printf("open application log: %v", err)
		return
	}
	appLog = &boundedLog{file: file}
	if err := NekoLogConfigure(limitKB, setting); err != nil {
		log.Printf("limit application log: %v", err)
	}
	log.SetFlags(log.LstdFlags | log.LUTC)
	log.SetOutput(coreLogWriter{})
}

func appLogLevel() sblog.Level {
	return sblog.Level(appLogThreshold.Load())
}

func NekoLogConfigure(limitKB, setting int32) error {
	level := sblog.LevelInfo
	switch setting {
	case 0:
		level = sblog.LevelPanic
	case 1:
		level = sblog.LevelWarn
	case 3:
		level = sblog.LevelDebug
	case 4:
		level = sblog.LevelTrace
	}
	appLogThreshold.Store(uint32(level))
	if appLog == nil {
		return nil
	}
	limit := int64(min(max(limitKB, minLogSizeKB), maxLogSizeKB)) * 1024
	return appLog.resize(limit)
}

func NekoLogWrite(level int32, message string) {
	switch level {
	case 2: // android.util.Log.VERBOSE
		writeAppLog(sblog.LevelTrace, message)
	case 3:
		writeAppLog(sblog.LevelDebug, message)
	case 4:
		writeAppLog(sblog.LevelInfo, message)
	case 5:
		writeAppLog(sblog.LevelWarn, message)
	case 6:
		writeAppLog(sblog.LevelError, message)
	}
}

func writeAppLog(level sblog.Level, message string) {
	if level <= appLogLevel() {
		log.Output(2, message)
	}
}

type coreLogWriter struct{}

func (coreLogWriter) Write(data []byte) (int, error) {
	// The standard Go logger has no severity. Keep native diagnostics unless logging is off.
	if appLogLevel() == sblog.LevelPanic {
		return len(data), nil
	}
	return appLog.Write(data)
}

func (l *boundedLog) locked(action func() error) error {
	l.access.Lock()
	defer l.access.Unlock()
	for {
		err := unix.Flock(int(l.file.Fd()), unix.LOCK_EX)
		if errors.Is(err, unix.EINTR) {
			continue
		}
		if err != nil {
			return err
		}
		break
	}
	defer unix.Flock(int(l.file.Fd()), unix.LOCK_UN)
	return action()
}

func (l *boundedLog) Write(data []byte) (int, error) {
	written := len(data)
	if len(data) > maxLogRecord {
		data = fmt.Appendf(nil, "[Oversized log record omitted (%d bytes)]\n", written)
	}
	err := l.locked(func() error {
		info, err := l.file.Stat()
		if err != nil {
			return err
		}
		if info.Size()+int64(len(data)) > l.limit {
			if err := l.keepTail(info.Size(), l.limit/2); err != nil {
				return err
			}
		}
		_, err = l.file.Write(data)
		return err
	})
	if err != nil {
		return 0, err
	}
	return written, nil
}

func (l *boundedLog) resize(limit int64) error {
	return l.locked(func() error {
		oldLimit := l.limit
		l.limit = limit
		if oldLimit == limit {
			return nil
		}
		info, err := l.file.Stat()
		if err != nil || info.Size() <= limit {
			return err
		}
		return l.keepTail(info.Size(), limit)
	})
}

func (l *boundedLog) keepTail(size, limit int64) error {
	var tail bytes.Buffer
	if err := l.copyTail(&tail, size, limit); err != nil {
		return err
	}
	if err := l.file.Truncate(0); err != nil {
		return err
	}
	_, err := l.file.Write(tail.Bytes())
	return err
}

func (l *boundedLog) copyTail(dst io.Writer, size, limit int64) error {
	offset := max(size-limit, 0)
	reader := bufio.NewReader(io.NewSectionReader(l.file, offset, size-offset))
	if offset > 0 {
		var previous [1]byte
		if _, err := l.file.ReadAt(previous[:], offset-1); err != nil {
			return err
		}
		if previous[0] != '\n' {
			// Discard the partial first line without allocating it.
			for {
				_, err := reader.ReadSlice('\n')
				if errors.Is(err, bufio.ErrBufferFull) {
					continue
				}
				if errors.Is(err, io.EOF) {
					return nil
				}
				if err != nil {
					return err
				}
				break
			}
		}
	}
	_, err := io.Copy(dst, reader)
	return err
}

func (l *boundedLog) clear() error {
	return l.locked(func() error { return l.file.Truncate(0) })
}

// NekoLogSnapshot copies a consistent, bounded tail into an app-owned temporary file.
func NekoLogSnapshot(path string, maxBytes int32) error {
	if appLog == nil {
		return nil
	}
	output, err := os.OpenFile(path, os.O_WRONLY|os.O_TRUNC, 0600)
	if err != nil {
		return err
	}
	defer output.Close()
	return appLog.locked(func() error {
		info, err := appLog.file.Stat()
		if err != nil {
			return err
		}
		limit := appLog.limit
		if maxBytes > 0 {
			limit = min(limit, int64(maxBytes))
		}
		return appLog.copyTail(output, info.Size(), limit)
	})
}
