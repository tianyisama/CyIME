package com.kingzcheung.xime.model

object ContextModelCatalog {
    const val LIGHT = "context-light"
    const val STANDARD = "context-standard"
    private const val SMALL = "https://huggingface.co/msime/pinyin-ime-keystroke-reranker-25M/resolve/9ce963999bd40ebede9f73f7e39a200e8d50f25e/"
    private const val FULL = "https://raw.githubusercontent.com/shenmin/cassotis-ime/6c3ad0d2c0d6dbf68542e232f7d411876141542a/data/models/char_lm/"

    fun contains(id: String): Boolean = id == LIGHT || id == STANDARD

    val models = listOf(
        ModelInfo(LIGHT, "轻量前文模型", "根据光标前文调整中文候选，CPU 本地运行。", ModelCategory.CANDIDATE,
            versions = listOf(ModelVersion("msime25-9ce96399", size = "29.5 MB", files = listOf(
                ModelFile("lm_step.ort", SMALL + "lm_step.ort", "827d9ecae4fdfb8ac06d15fbcef827705a55f72ea5e39c96f805f2f1350ee58f", 30834960),
                ModelFile("model.json", SMALL + "model.json", "fdeb4f150fd6a9f937b130ccef4f3248436a9b783202e125fd0a2d1fe3661283", 954),
                ModelFile("vocab.json", SMALL + "vocab.json", "d7fb2e70de9f0c2c65b822a8fbf604655bfef6d0dcd8f1975d73f1cd5ea7f038", 85613),
            )))),
        ModelInfo(STANDARD, "标准前文模型", "中文候选排序更准，同时需要轻量前文模型。CPU 本地运行。", ModelCategory.CANDIDATE,
            versions = listOf(ModelVersion("cassotis-6c3ad0d2", size = "169.3 MB", files = listOf(
                ModelFile("char_lm.onnx", "", "fdd4f8e9bf3c069bd95f5a3e2ae873f8472e96e621e8a193e6e9e259c2b64897", 177248872,
                    parts = listOf(
                        ModelFilePart(FULL + "char_lm.onnx.000", "429db61f9b278eec6643303be673edc8157b7899af960e4428e9af9d19213ae0", 52428800),
                        ModelFilePart(FULL + "char_lm.onnx.001", "9fce9c023e2bf0c41be250128139158f19582b387da4618e90469836c3f9514b", 52428800),
                        ModelFilePart(FULL + "char_lm.onnx.002", "665ff660fc54b0b487e4972f81d49bba689c8033fcb2d591a58472d98c928db9", 52428800),
                        ModelFilePart(FULL + "char_lm.onnx.003", "e7c79037111991d812b4632f5ea31091b9e0c6f7ff7593ac83497c843e93b052", 19962472),
                    )),
                ModelFile("char_lm_vocab.bin", FULL + "char_lm_vocab.bin", "376c19b415024a2350083ca7c229bbe9f1d11191e562ef8ee174fd3afe7ec120", 48080),
                ModelFile("pinyin_readings.json", FULL + "pinyin_readings.json", "77a7cb4bc2b4159d78af78d25032f30de0f22376f3dfb961c85fe16f05877433", 235074),
            ))), dependencies = listOf(LIGHT)),
    )
}

internal fun usesRimeModelAssets(model: ModelInfo): Boolean =
    model.category == ModelCategory.CANDIDATE && !ContextModelCatalog.contains(model.id)

internal fun modelDependencyOrder(model: ModelInfo, find: (String) -> ModelInfo?): List<ModelInfo> {
    val visiting = hashSetOf<String>()
    val visited = hashSetOf<String>()
    val result = mutableListOf<ModelInfo>()
    fun visit(item: ModelInfo) {
        if (item.id in visited) return
        require(visiting.add(item.id)) { "模型依赖存在循环" }
        item.dependencies.forEach { id -> visit(requireNotNull(find(id)) { "找不到依赖模型：$id" }) }
        visiting.remove(item.id)
        visited += item.id
        if (item.id != model.id) result += item
    }
    visit(model)
    return result
}
