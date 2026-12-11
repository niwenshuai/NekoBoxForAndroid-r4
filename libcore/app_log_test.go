package libcore

import (
	"bytes"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
)

func TestLogTrimAndSnapshotBoundLegacyFile(t *testing.T) {
	path := filepath.Join(t.TempDir(), "neko.log")
	file, err := os.OpenFile(path, os.O_CREATE|os.O_RDWR|os.O_APPEND, 0600)
	if err != nil {
		t.Fatal(err)
	}
	defer file.Close()
	const legacySize = int64(3 * 1024 * 1024 * 1024)
	if err := file.Truncate(legacySize); err != nil {
		t.Fatal(err)
	}
	if _, err := file.WriteString("\nold entry\nlatest entry\n"); err != nil {
		t.Fatal(err)
	}
	logger := &boundedLog{file: file}
	if err := logger.resize(50 * 1024); err != nil {
		t.Fatal(err)
	}
	if info, err := file.Stat(); err != nil || info.Size() > 50*1024 {
		t.Fatalf("legacy log was not bounded: %v, %v", info, err)
	}
	content, err := os.ReadFile(path)
	if err != nil || string(content) != "old entry\nlatest entry\n" {
		t.Fatalf("unexpected retained contents: %q (%v)", content, err)
	}
	var latest bytes.Buffer
	if err := logger.copyTail(&latest, int64(len(content)), 14); err != nil {
		t.Fatal(err)
	}
	if latest.String() != "latest entry\n" {
		t.Fatalf("snapshot began with a partial record: %q", latest.String())
	}
}

func TestLogRemainsBoundedWithSeparateWriters(t *testing.T) {
	const limit = 50 * 1024
	path := filepath.Join(t.TempDir(), "neko.log")
	var goroutines sync.WaitGroup
	for i := range 2 {
		file, err := os.OpenFile(path, os.O_CREATE|os.O_RDWR|os.O_APPEND, 0600)
		if err != nil {
			t.Fatal(err)
		}
		defer file.Close()
		logger := &boundedLog{file: file, limit: limit}
		goroutines.Add(1)
		go func() {
			defer goroutines.Done()
			for j := range 400 {
				line := fmt.Appendf(nil, "%d/%d %s\n", i, j, strings.Repeat("x", 310))
				if _, err := logger.Write(line); err != nil {
					t.Error(err)
					return
				}
				info, err := file.Stat()
				if err != nil || info.Size() > limit {
					t.Errorf("log exceeded the live cap: %v, %v", info, err)
					return
				}
			}
		}()
	}
	goroutines.Wait()
	content, err := os.ReadFile(path)
	if err != nil || len(content) > limit || !bytes.HasSuffix(content, []byte("\n")) {
		t.Fatalf("unexpected final log size or boundary: %d bytes (%v)", len(content), err)
	}
}
