package dev.aiharness.toolchain

import android.content.Context
import android.content.pm.PackageManager
import android.os.*
import org.json.JSONObject
import java.util.concurrent.Executors

/** Shared, signature-checked endpoint; provider transport also works when an OEM rejects bindService. */
object ToolchainEndpoint {
 private val executor=Executors.newSingleThreadExecutor()
 private var endpoint:Messenger?=null
 @Synchronized fun messenger(context:Context):Messenger{
    endpoint?.let{return it};val app=context.applicationContext
    return Messenger(Handler(Looper.getMainLooper()){message->
        if(message.sendingUid<=0 || app.checkPermission("com.jimes.aiharness.toolchain.ACCESS",-1,message.sendingUid)!=PackageManager.PERMISSION_GRANTED)return@Handler true
        val reply=message.replyTo?:return@Handler true
        val input=message.data.getString("request").orEmpty();val id=message.data.getString("request_id").orEmpty()
        if(input.length>32768 || id.length>100)return@Handler true
        executor.execute{
            val result=runCatching{ApkPipeline(app).perform(JSONObject(input))}.getOrElse{JSONObject().put("ok",false).put("error",it.message?:it.javaClass.simpleName)}
            runCatching{reply.send(Message.obtain(null,1).apply{data=Bundle().apply{putString("request_id",id);putString("result",result.toString())}})}
        };true
    }).also{endpoint=it}
 }
}
