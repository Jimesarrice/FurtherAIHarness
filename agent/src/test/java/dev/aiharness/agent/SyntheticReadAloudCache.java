package dev.aiharness.agent;

import dev.aiharness.core.engine.ReadAloudCache;
import java.io.File;
import kotlin.Unit;

/** Test-only bridge to the Kotlin-internal identity seam: Windows fileKey can be null. */
final class SyntheticReadAloudCache {
    static ReadAloudCache create(File root) {
        return new ReadAloudCache(root, (path, attrs) -> path.getFileName().toString(), path -> Unit.INSTANCE);
    }

    private SyntheticReadAloudCache() {}
}
