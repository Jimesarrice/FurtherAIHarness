package dev.aiharness.feature.chat

import android.app.ActivityManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.aiharness.MainActivity
import dev.aiharness.agent.*
import dev.aiharness.core.data.db.*
import dev.aiharness.core.engine.*
import dev.aiharness.core.session.*
import dev.aiharness.device.ChatExecutionService
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChatParallelDeviceTest {
    @Test fun twoSessionsSurviveRouteDisposalAndActivityBackground()=runBlocking{
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val context=instrumentation.targetContext
        val progress=File(context.getExternalFilesDir(null),"v180-acceptance/chat-progress.txt").apply{parentFile!!.mkdirs();writeText("started\n")}
        fun stage(value:String){progress.appendText("${System.currentTimeMillis()} $value\n")}
        stage("preparing")
        val provider=ProviderEntity(id="device-provider",name="Offline acceptance",apiType="openai",baseUrl="https://offline.example/v1",keyRef=null,createdAt=1)
        val model=ModelEntity("device-model",provider.id,"offline-model","Offline model",addedAt=1)
        val store=FakeChatStore(listOf("device-alpha","device-beta").map{SessionEntity(it,null,it,"device-model",createdAt=1,updatedAt=1)},listOf(model),listOf(provider))
        val events=InMemoryEventStore()
        val started=ConcurrentHashMap<String,CompletableDeferred<Unit>>()
        val gates=mapOf("alpha" to CompletableDeferred<Unit>(),"beta" to CompletableDeferred<Unit>())
        val stops=AtomicInteger()
        val factory=object:ChatEngineFactory{
            override fun create(provider:ProviderEntity,apiKey:String?,modelId:String?,contextLimit:Int?)=object:CompletionEngine{
                override val id="device-offline"
                override fun stream(request:GenerateRequest)=flow{
                    val label=request.messages.last{it.role==Role.USER}.content
                    emit(StreamChunk.ReasoningDelta(0,"思考".repeat(17000)))
                    emit(StreamChunk.TextDelta(0,"$label partial"))
                    started.getOrPut(label){CompletableDeferred()}.complete(Unit)
                    gates[label]?.await()
                    emit(StreamChunk.TextDelta(0," complete"));emit(StreamChunk.Finish(FinishReason.STOP))
                }
                override suspend fun stop(){stops.incrementAndGet()}
            }
        }
        val host=object:HostTools{
            override fun definitions()=emptyList<ToolDefinition>()
            override fun sessionActivity(sessionId:String,title:String,running:Boolean,awaitingApproval:Boolean){ChatExecutionService.update(context,sessionId,title,running,awaitingApproval)}
        }
        lateinit var registry:ChatRuntimeRegistry
        var registryReady=false
        lateinit var alpha:ChatViewModel
        lateinit var beta:ChatViewModel
        val owner=object:ViewModelStoreOwner{override val viewModelStore=ViewModelStore()}
        fun shell(command:String)=android.os.ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).bufferedReader().use{it.readText()}
        stage("before-activity-launch")
        shell("am start -W -n ${context.packageName}/dev.aiharness.MainActivity")
        stage("activity-command-returned")
        try{
            withTimeout(10000){
                var resumed=false
                while(!resumed){instrumentation.runOnMainSync{resumed=androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED).any{it is MainActivity}};if(!resumed)delay(40)}
            }
            stage("creating-runtimes")
            instrumentation.runOnMainSync{
                registry=ChatRuntimeRegistry(store,factory,FakeLocalChatModelSource(),FakeDeepSeekChatTools(),FakeToolRegistryFactory(),events,Dispatchers.IO,host)
                registryReady=true
                val route=ViewModelProvider(owner,object:ViewModelProvider.Factory{
                    override fun <T:ViewModel> create(modelClass:Class<T>):T{
                        @Suppress("UNCHECKED_CAST")
                        return ChatRouteViewModel(SavedStateHandle(mapOf("sessionId" to "device-alpha")),registry) as T
                    }
                })[ChatRouteViewModel::class.java]
                alpha=route.runtime;beta=registry.get("device-beta")
            }
            withTimeout(10000){alpha.state.first{it.historyLoaded && it.session!=null && it.selectedModelEntityId!=null};beta.state.first{it.historyLoaded && it.session!=null && it.selectedModelEntityId!=null}}
            stage("sending")
            instrumentation.runOnMainSync{assertTrue(alpha.send("alpha"));assertTrue(beta.send("beta"))}
            stage("waiting-streams")
            withTimeout(10000){while(started.keys.size<2)delay(20)}
            instrumentation.runOnMainSync{
                owner.viewModelStore.clear()
                assertSame(alpha,registry.get("device-alpha"))
                assertTrue(alpha.send("alpha queued"));assertTrue(alpha.send("withdraw me"))
            }
            withTimeout(10000){alpha.state.first{it.pendingInputs.size==2}}
            instrumentation.runOnMainSync{alpha.withdrawPending(alpha.state.value.pendingInputs.last().id)}
            withTimeout(10000){alpha.state.first{it.pendingInputs.size==1}}
            val manager=context.getSystemService(ActivityManager::class.java)
            withTimeout(10000){while(manager.getRunningServices(100).none{it.service.className==ChatExecutionService::class.java.name && it.foreground})delay(50)}
            stage("going-home")
            shell("input keyevent KEYCODE_HOME")
            stage("home-command-returned")
            withTimeout(10000){
                var stopped=false
                while(!stopped){instrumentation.runOnMainSync{stopped=androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(androidx.test.runner.lifecycle.Stage.STOPPED).any{it is MainActivity}};if(!stopped)delay(40)}
            }
            assertTrue(alpha.state.value.running);assertTrue(beta.state.value.running)
            gates.getValue("alpha").complete(Unit)
            withTimeout(15000){alpha.state.first{!it.running && it.pendingInputs.isEmpty() && it.messages.any{m->m.role==Role.ASSISTANT && m.content=="alpha queued partial complete"}}}
            assertTrue("Other session remains independent",beta.state.value.running)
            gates.getValue("beta").complete(Unit)
            withTimeout(10000){beta.state.first{!it.running && it.messages.any{m->m.role==Role.ASSISTANT && m.content=="beta partial complete"}}}
            assertEquals(0,stops.get())
            assertFalse(alpha.state.value.messages.any{it.content=="withdraw me"})
            assertEquals(34000,alpha.state.value.messages.last{it.role==Role.ASSISTANT}.reasoning.length)
            assertEquals(2,events.events("device-alpha").count{it.event is SessionEvent.TurnStart})
            File(context.getExternalFilesDir(null),"v180-acceptance").apply{mkdirs()}.resolve("chat-parallel.txt").writeText("twoSessionsStarted=true\nrouteDisposedWithoutStop=true\nforegroundServiceRunning=true\nactivityBackground=true\nindependentCompletion=true\nqueuedTurnCompleted=true\nwithdrawnInputNeverSent=true\nreasoningChars=34000\nengineStopCalls=0\n")
        }finally{
            if(registryReady)instrumentation.runOnMainSync{registry.release("device-alpha");registry.release("device-beta")}
            instrumentation.runOnMainSync{owner.viewModelStore.clear()}
        }
    }
}
