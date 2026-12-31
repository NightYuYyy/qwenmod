package me.rerere.rikkahub.ui.activity

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import me.rerere.rikkahub.ACTION_TRANSLATE_TEXT
import me.rerere.rikkahub.RouteActivity

/**
 * 划词菜单「大小姐翻译」入口：把选中文字交给 App 内置翻译页，打开后立即翻译。
 */
class ProcessTextTranslateActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null && intent.action == Intent.ACTION_PROCESS_TEXT) {
            val text = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString().orEmpty()
            startActivity(
                Intent(this, RouteActivity::class.java).apply {
                    action = ACTION_TRANSLATE_TEXT
                    putExtra(Intent.EXTRA_PROCESS_TEXT, text)
                }
            )
        }
        finish()
    }
}
