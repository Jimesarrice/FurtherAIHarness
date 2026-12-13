package dev.aiharness.toolchain

import android.app.Activity
import android.os.Bundle
import android.widget.*

class ToolchainActivity:Activity(){
    override fun onCreate(savedInstanceState:Bundle?){super.onCreate(savedInstanceState)
        val text=TextView(this).apply{textSize=15f;setPadding(24,24,24,24);text="Harness 旧签名迁移助手 1.0.2-migration.1\n\n新工程使用主APP内置工具链，无需本助手。仅在需要迁移旧工程开发签名时覆盖更新到此版本；迁移在主APP D设置发起，原密钥保留。\n\n正在检查环境…"}
        val button=Button(this).apply{setText("运行离线构建自检");setOnClickListener{isEnabled=false;text.append("\n\n正在编译示例、验证失败测试和签名复用…");Thread{val result=runCatching{ToolchainSelfTest.run(this@ToolchainActivity).toString(2)}.getOrElse{it.stackTraceToString()};runOnUiThread{text.append("\n\n$result");isEnabled=true};android.util.Log.i("AIH-TOOLCHAIN-TEST",result)}.start()}}
        setContentView(ScrollView(this).apply{addView(LinearLayout(this@ToolchainActivity).apply{orientation=LinearLayout.VERTICAL;setOnApplyWindowInsetsListener{view,insets->view.setPadding(insets.systemWindowInsetLeft,insets.systemWindowInsetTop,insets.systemWindowInsetRight,insets.systemWindowInsetBottom);insets};addView(button);addView(text)})})
        Thread{val result=runCatching{ToolRuntime(this).probe()}.fold({it},{it.stackTraceToString()});runOnUiThread{text.append("\n\n$result")};android.util.Log.i("AIH-TOOLCHAIN",result)}.start()
    }
}
