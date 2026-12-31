package me.rerere.rikkahub.ui.activity

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import me.rerere.rikkahub.RouteActivity

/**
 * 划词菜单「问问大小姐」入口：保持原来选中文字后进入分享/聊天流程的行为，只换一个独立菜单名。
 */
class ProcessTextAskActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null && intent.action == Intent.ACTION_PROCESS_TEXT) {
            val text = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString().orEmpty()
            startActivity(
                Intent(this, RouteActivity::class.java).apply {
                    action = Intent.ACTION_PROCESS_TEXT
                    putExtra(Intent.EXTRA_PROCESS_TEXT, text)
                }
            )
        }
        finish()
    }
}
