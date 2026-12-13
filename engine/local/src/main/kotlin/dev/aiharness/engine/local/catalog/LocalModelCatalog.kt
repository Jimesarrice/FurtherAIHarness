package dev.aiharness.engine.local.catalog

import dev.aiharness.engine.local.moe.MoeModelProfile

/**
 * 端侧模型目录（本批预置两条 4.7 条目）。
 *
 * 数值来源（全部一手核实，09 分册 §2）：
 * - LES 拆分版尺寸：ModelScope API 快照 apps-gguf-files.json（主文件精确字节+SHA256）
 *   与 iOS MiniCPMModelConst.swift（experts 分片/manifest/mmproj/DSpark 字节数+MD5）；
 * - 1B 尺寸：iOS MiniCPMV47_1BConst.downloadFiles（精确字节）；
 * - URL 模式：Android demo LlamaEngine.kt:356-357（HF resolve/main、MS resolve/master）。
 *
 * 下载器（断点续传、双镜像竞速、MD5/字节数双校验）在后续批次实现；
 * 本目录只提供「下载什么、从哪下、放到哪、多大」的完整事实。
 */

/** 引擎后端：official = llama.cpp ≥ PR#29416；omni = llama.cpp-omni（LES）。 */
enum class LocalBackend { OFFICIAL, OMNI }

data class ModelFile(
    /** 仓库内相对路径。 */
    val remotePath: String,
    /** 设备落盘名（相对模型目录；可含子目录，如 experts/layer_000.bin）。 */
    val localName: String,
    val bytes: Long,
    val md5: String? = null,
    val sha256: String? = null,
)

data class LocalModelEntry(
    val id: String,
    val displayName: String,
    val backend: LocalBackend,
    /** 设备上的模型目录名（Documents/files 下）。 */
    val dirName: String,
    /** 推荐最低 RAM（GiB，标称）。 */
    val minRamGiB: Int,
    val hfRepo: String,
    val hfBranch: String,
    val msRepo: String,
    val msBranch: String,
    /** 必需文件（主模型 + mmproj + experts 全套）。 */
    val files: List<ModelFile>,
    /** 可选文件（DSpark 草稿等；缺失不阻塞加载）。 */
    val optionalFiles: List<ModelFile> = emptyList(),
    val defaultNCtx: Int = 4096,
    val vision: Boolean = true,
    /** MoE 预算 profile；稠密模型为 null。 */
    val moeProfile: MoeModelProfile? = null,
) {
    fun hfUrl(file: ModelFile): String =
        "https://huggingface.co/$hfRepo/resolve/$hfBranch/${file.remotePath}"

    fun msUrl(file: ModelFile): String =
        "https://www.modelscope.cn/models/$msRepo/resolve/$msBranch/${file.remotePath}"

    fun requiredBytes(): Long = files.sumOf { it.bytes }
    fun totalBytesWithOptional(): Long = requiredBytes() + optionalFiles.sumOf { it.bytes }

    val isMoeSsd: Boolean get() = moeProfile != null
}

object LocalModelCatalog {

    private const val HF_REPO = "tc-mb/MiniCPM-V-Apps-gguf"
    private const val MS_REPO = "zerg13/MiniCPM-V-Apps-gguf"
    private const val DIR_35B = "MiniCPM-V-4.7-35B-A3B"

    /** experts 分片常量（iOS expertLayerCount / expertLayerBytes）。 */
    const val EXPERT_LAYER_COUNT = 40
    const val EXPERT_LAYER_BYTES = 346_030_080L
    const val EXPERT_MANIFEST_BYTES = 73_668L

    private fun expertFiles(): List<ModelFile> = buildList {
        add(
            ModelFile(
                remotePath = "$DIR_35B/experts/manifest.json",
                localName = "experts/manifest.json",
                bytes = EXPERT_MANIFEST_BYTES,
            )
        )
        for (i in 0 until EXPERT_LAYER_COUNT) {
            // 必须用 Locale.ROOT：默认 locale 下 %03d 在阿拉伯语/印地语等设备上
            // 会输出本地化数字，拼出来的文件名与仓库实物不符（下载 404）。
            val name = String.format(java.util.Locale.ROOT, "layer_%03d.bin", i)
            add(
                ModelFile(
                    remotePath = "$DIR_35B/experts/$name",
                    localName = "experts/$name",
                    bytes = EXPERT_LAYER_BYTES,
                )
            )
        }
    }

    /**
     * MiniCPM-V 4.7 35B-A3B（MoE-SSD + LES）。
     * 必需 ≈16.62 GB（十进制）；官方口径预留 ~17 GB 空闲存储。
     * 主文件与 experts/ 必须配套（错配拒载）；mmproj 必须带 v.tok_embd_sep。
     */
    val MINICPM_V_4_7_35B_A3B_LES = LocalModelEntry(
        id = "minicpm-v-4.7-35b-a3b-les",
        displayName = "MiniCPM-V 4.7 35B-A3B",
        backend = LocalBackend.OMNI,
        dirName = "MiniCPMV47",
        minRamGiB = 12,
        hfRepo = HF_REPO, hfBranch = "main",
        msRepo = MS_REPO, msBranch = "master",
        files = buildList {
            add(
                ModelFile(
                    remotePath = "$DIR_35B/MiniCPM-V-4_7-35B-A3B-mix_q3gud_im-les.gguf",
                    localName = "MiniCPM-V-4_7-35B-A3B-mix_q3gud_im-les.gguf",
                    bytes = 1_662_732_800L,
                    sha256 = "a1e700ae07b0d46ccf06b3fc65da503ef3adaeaa149b741a3da04fb48d8f2f83",
                )
            )
            add(
                ModelFile(
                    remotePath = "$DIR_35B/mmproj-model-f16.gguf",
                    localName = "mmproj-model-f16.gguf",
                    bytes = 1_119_575_840L,
                    md5 = "2a705dfc7184f504086f48bd109e27a2",
                )
            )
            addAll(expertFiles())
        },
        optionalFiles = listOf(
            ModelFile(
                remotePath = "drafts/MiniCPMV47-35B-A3B-DSpark-Q8_0.gguf",
                localName = "MiniCPMV47-DSpark-Q8_0.gguf",
                bytes = 424_570_592L,
                md5 = "5baaabfb8f7e8a2f87786b4c179ac513",
            ),
        ),
        defaultNCtx = 4096,
        vision = true,
        moeProfile = MoeModelProfile.MINICPM_V_4_7_35B_A3B,
    )

    /**
     * MiniCPM-V 4.7 1B（稠密，全驻留）。official 后端即可。
     * 视觉塔与 35B 的 mmproj 不同文件（1,108,746,816 B），不可混用。
     */
    val MINICPM_V_4_7_1B = LocalModelEntry(
        id = "minicpm-v-4.7-1b",
        displayName = "MiniCPM-V 4.7 1B",
        backend = LocalBackend.OFFICIAL,
        dirName = "MiniCPMV47_1B",
        minRamGiB = 4,
        hfRepo = HF_REPO, hfBranch = "main",
        msRepo = MS_REPO, msBranch = "master",
        files = listOf(
            ModelFile(
                remotePath = "MiniCPM-V-4.7-1B/MiniCPM-V-4_7-1B-Q4_K_M.gguf",
                localName = "MiniCPM-V-4_7-1B-Q4_K_M.gguf",
                bytes = 672_003_584L,
            ),
            ModelFile(
                remotePath = "MiniCPM-V-4.7-1B/mmproj-model-f16.gguf",
                localName = "mmproj-model-f16.gguf",
                bytes = 1_108_746_816L,
            ),
        ),
        defaultNCtx = 4096,
        vision = true,
        moeProfile = null,
    )

    val entries: List<LocalModelEntry> = listOf(MINICPM_V_4_7_35B_A3B_LES, MINICPM_V_4_7_1B)

    fun byId(id: String): LocalModelEntry? = entries.firstOrNull { it.id == id }
}