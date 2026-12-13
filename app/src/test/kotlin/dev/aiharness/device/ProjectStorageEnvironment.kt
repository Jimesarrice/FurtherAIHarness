package dev.aiharness.device

import android.os.Environment
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowEnvironment

/** Robolectric 4.16 has no built-in shadow for this Android 11 all-files API. */
@Implements(Environment::class)
class ProjectStorageEnvironment:ShadowEnvironment(){
    companion object{
        var permitted=false
        @JvmStatic @Implementation fun isExternalStorageManager()=permitted
    }
}
