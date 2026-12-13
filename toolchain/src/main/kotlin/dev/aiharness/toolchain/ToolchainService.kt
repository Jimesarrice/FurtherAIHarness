package dev.aiharness.toolchain

import android.app.Service
import android.content.Intent
import android.os.IBinder

class ToolchainService:Service(){
 override fun onBind(intent:Intent):IBinder=ToolchainEndpoint.messenger(this).binder
}
