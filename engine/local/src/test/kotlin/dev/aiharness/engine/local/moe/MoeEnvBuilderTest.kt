package dev.aiharness.engine.local.moe

import dev.aiharness.engine.local.TestResources
import dev.aiharness.engine.local.moe.MoeMemoryPlanner.DeviceMemorySnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * LLAMA_MOE_* 环境变量装配。
 *
 * 语义一手依据：
 * - omni-src/src/llama-model.cpp moe_decode_window()：unset/空=关、"auto"=bank/层数、
 *   数值=c（夹到 [n_expert_used,1024]）、"0"=关；
 * - omni-moe-slot.cpp park_window_enabled()：unset/空=开、首字符 '0'=关；
 * - MBMtmd.mm apply_moe_decode_window_env：关窗口时**显式写 "0"** 覆盖同进程旧值；
 * - MBMtmd.mm apply_moe_prewarm_env：先 unsetenv，再 setenv(表文件路径)；
 * - MBMtmd.mm apply_spec_moe_window_env：WINDOW_MAX_ROWS = n_max + 1。
 *
 * 本项目约定：value 为空串 = JNI 侧 unsetenv。
 */
class MoeEnvBuilderTest {

    private val profile = MoeModelProfile.MINICPM_V_4_7_35B_A3B

    private fun planFor(
        c: Int,
        depth: Int = 8,
        prewarm: Int = 32,
        spec: Int = 0,
        gib: Double = 15.14,
    ): MoeMemoryPlanner.MoePlan = MoeMemoryPlanner.plan(
        DeviceMemorySnapshot(TestResources.gib(gib), 0L, 0L),
        profile,
        1_351_680L,
        4096,
        MoeConfig(
            expertsDir = "/m/experts",
            cacheWindowC = c,
            prefetchDepth = depth,
            prewarmLevel = prewarm,
            specDraftNMax = if (spec > 0) spec else 4,
            dsparkDraftPath = if (spec > 0) "/m/dspark.gguf" else null,
        ),
    )

    private val moeCfg = MoeConfig(expertsDir = "/m/experts")

    @Test
    fun managedKeysAreExactlySeven() {
        assertEquals(7, MoeEnvBuilder.MANAGED_KEYS.size)
        assertEquals(
            setOf(
                "LLAMA_MOE_DECODE_WINDOW",
                "LLAMA_MOE_LOOKAHEAD_PREFETCH",
                "LLAMA_MOE_LOOKAHEAD_PREFETCH_DEPTH",
                "LLAMA_MOE_PREWARM",
                "LLAMA_MOE_IO_THREADS",
                "LLAMA_MOE_PARK_WINDOW",
                "LLAMA_MOE_WINDOW_MAX_ROWS",
            ),
            MoeEnvBuilder.MANAGED_KEYS.toSet(),
        )
    }

    @Test
    fun everyBuildCoversAllManagedKeys() {
        for (c in listOf(0, 8, 48, 128)) {
            val env = MoeEnvBuilder.build(planFor(c), moeCfg)
            assertEquals(MoeEnvBuilder.MANAGED_KEYS.toSet(), env.keys)
        }
    }

    @Test
    fun windowOn_writesNumericC() {
        val env = MoeEnvBuilder.build(planFor(48), moeCfg)
        assertEquals("48", env[MoeEnvBuilder.KEY_DECODE_WINDOW])
        assertEquals("1", env[MoeEnvBuilder.KEY_LOOKAHEAD_PREFETCH])
        assertEquals("8", env[MoeEnvBuilder.KEY_LOOKAHEAD_PREFETCH_DEPTH])
    }

    @Test
    fun windowOff_writesExplicitZeroNotAuto() {
        // 关键：关窗口必须写 "0"。写空串会被引擎当「未设置」，
        // 同进程里先开过窗口再改关就覆盖不掉旧值（iOS 注释点名的坑）。
        val env = MoeEnvBuilder.build(planFor(0), moeCfg)
        assertEquals("0", env[MoeEnvBuilder.KEY_DECODE_WINDOW])
        assertEquals("", env[MoeEnvBuilder.KEY_PREWARM])
        assertEquals("", env[MoeEnvBuilder.KEY_WINDOW_MAX_ROWS])
    }

    @Test
    fun prefetchOff() {
        val env = MoeEnvBuilder.build(planFor(48, depth = 0), moeCfg)
        assertEquals("0", env[MoeEnvBuilder.KEY_LOOKAHEAD_PREFETCH])
        assertEquals("0", env[MoeEnvBuilder.KEY_LOOKAHEAD_PREFETCH_DEPTH])
        // 窗口仍开
        assertEquals("48", env[MoeEnvBuilder.KEY_DECODE_WINDOW])
    }

    @Test
    fun prewarmIsAFilePathNotALevel() {
        val path = "/data/user/0/dev.aiharness/files/moe_prewarm_k4t1.txt"
        val env = MoeEnvBuilder.build(planFor(48), moeCfg, prewarmTablePath = path)
        assertEquals(path, env[MoeEnvBuilder.KEY_PREWARM])
    }

    @Test
    fun prewarmWithoutMaterializedFileIsUnset() {
        val env = MoeEnvBuilder.build(planFor(48), moeCfg, prewarmTablePath = null)
        assertEquals("", env[MoeEnvBuilder.KEY_PREWARM])
        val env2 = MoeEnvBuilder.build(planFor(48), moeCfg, prewarmTablePath = "")
        assertEquals("", env2[MoeEnvBuilder.KEY_PREWARM])
    }

    @Test
    fun prewarmLevelZeroIsUnsetEvenWithPath() {
        val env = MoeEnvBuilder.build(planFor(48, prewarm = 0), moeCfg, prewarmTablePath = "/x.txt")
        assertEquals("", env[MoeEnvBuilder.KEY_PREWARM])
    }

    @Test
    fun windowMaxRowsIsNMaxPlusOne() {
        val plan = planFor(48, spec = 4)
        assertEquals(4, plan.specDraftNMax)
        assertEquals("5", MoeEnvBuilder.build(plan, moeCfg)[MoeEnvBuilder.KEY_WINDOW_MAX_ROWS])

        val plan6 = planFor(48, spec = 16)
        assertEquals(6, plan6.specDraftNMax) // 窗口 56 slot → maxRows 7 → n_max 6
        assertEquals("7", MoeEnvBuilder.build(plan6, moeCfg)[MoeEnvBuilder.KEY_WINDOW_MAX_ROWS])
    }

    @Test
    fun parkWindowDefaultIsUnsetAndDisableIsZero() {
        assertEquals("", MoeEnvBuilder.build(planFor(48), moeCfg)[MoeEnvBuilder.KEY_PARK_WINDOW])
        assertEquals(
            "0",
            MoeEnvBuilder.build(planFor(48), moeCfg.copy(parkWindow = false))[MoeEnvBuilder.KEY_PARK_WINDOW],
        )
    }

    @Test
    fun ioThreadsClampedToEngineRange() {
        assertEquals("4", MoeEnvBuilder.build(planFor(48), moeCfg)[MoeEnvBuilder.KEY_IO_THREADS])
        assertEquals("1", MoeEnvBuilder.build(planFor(48), moeCfg.copy(ioThreads = 0))[MoeEnvBuilder.KEY_IO_THREADS])
        assertEquals("1", MoeEnvBuilder.build(planFor(48), moeCfg.copy(ioThreads = -7))[MoeEnvBuilder.KEY_IO_THREADS])
        assertEquals("64", MoeEnvBuilder.build(planFor(48), moeCfg.copy(ioThreads = 1000))[MoeEnvBuilder.KEY_IO_THREADS])
        assertEquals("16", MoeEnvBuilder.build(planFor(48), moeCfg.copy(ioThreads = 16))[MoeEnvBuilder.KEY_IO_THREADS])
    }

    @Test
    fun densePathClearsEverything() {
        // 同进程从 MoE 切回稠密：即使 plan 里带着 MoE 值，也必须全清。
        val dense = MoeConfig(expertsDir = null)
        val env = MoeEnvBuilder.build(planFor(128, spec = 4), dense, prewarmTablePath = "/x.txt")
        assertEquals(MoeEnvBuilder.MANAGED_KEYS.toSet(), env.keys)
        assertTrue(env.values.all { it.isEmpty() })
    }

    @Test
    fun densePlanFromPlannerAlsoClears() {
        val densePlan = MoeMemoryPlanner.plan(
            DeviceMemorySnapshot(TestResources.gib(15.14), 0L, 0L),
            profile, 1_351_680L, 4096, MoeConfig(expertsDir = null),
        )
        val env = MoeEnvBuilder.build(densePlan, MoeConfig(expertsDir = null))
        assertTrue(env.values.all { it.isEmpty() })
    }

    @Test
    fun valuesAreNeverNullAndAlwaysStrings() {
        val env = MoeEnvBuilder.build(planFor(128, spec = 4), moeCfg, "/x.txt")
        for (k in MoeEnvBuilder.MANAGED_KEYS) {
            assertTrue("缺少键 $k", env.containsKey(k))
        }
        // 数值键必须是纯十进制（引擎用 atoi/strtol 解析）
        for (k in listOf(
            MoeEnvBuilder.KEY_DECODE_WINDOW,
            MoeEnvBuilder.KEY_LOOKAHEAD_PREFETCH,
            MoeEnvBuilder.KEY_LOOKAHEAD_PREFETCH_DEPTH,
            MoeEnvBuilder.KEY_IO_THREADS,
            MoeEnvBuilder.KEY_WINDOW_MAX_ROWS,
        )) {
            assertTrue("$k=${env[k]} 应为十进制", env[k]!!.matches(Regex("-?\\d+")))
        }
    }

    @Test
    fun windowCEqualsPlanC() {
        // env 里的 c 必须与规划器生效值一致（不能是请求值）。
        for (req in listOf(8, 24, 48, 96, 144, 200)) {
            val plan = planFor(req, gib = 7.45)
            val env = MoeEnvBuilder.build(plan, moeCfg)
            assertEquals(plan.cacheWindowC.toString(), env[MoeEnvBuilder.KEY_DECODE_WINDOW])
        }
    }
}