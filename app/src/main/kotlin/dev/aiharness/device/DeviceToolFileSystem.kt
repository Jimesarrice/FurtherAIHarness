package dev.aiharness.device

import android.content.Context
import android.os.Environment
import dev.aiharness.agent.SafeFileSystem
import java.io.File

internal fun deviceToolFileSystem(context: Context, capabilities: CapabilityBroker): SafeFileSystem =
    SafeFileSystem(
        workspace = File(context.filesDir, "agent-files").apply { mkdirs() },
        writableRoots = {
            // StorageManager may expose no mounted volume. Keep the private workspace usable,
            // but never grant an external root if the platform cannot verify it.
            try {
                if (capabilities.granted("files")) listOfNotNull(Environment.getExternalStorageDirectory()) else emptyList()
            } catch (_: IndexOutOfBoundsException) {
                emptyList()
            } catch (_: SecurityException) {
                emptyList()
            }
        },
        readOnlyRoots = { listOf(File(context.cacheDir, "chat-attachments")) },
    )
