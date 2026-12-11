package io.nekohasekai.sagernet.ui

import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import moe.matsuri.nb4a.utils.SendLog
import java.io.IOException

class BlankActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // process crash log
        val title = intent?.getStringExtra("sendLog")
        if (title == null) {
            finish()
            return
        }
        lifecycleScope.launch {
            try {
                SendLog.sendLog(this@BlankActivity, title)
            } catch (error: IOException) {
                Toast.makeText(this@BlankActivity, error.message, Toast.LENGTH_SHORT).show()
            } finally {
                finish()
            }
        }
    }

}
