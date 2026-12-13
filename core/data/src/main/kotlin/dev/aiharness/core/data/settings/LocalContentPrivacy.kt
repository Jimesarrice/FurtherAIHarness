package dev.aiharness.core.data.settings

/** Controls disclosure of local content to models and tools. Operation approvals are independent. */
enum class LocalContentPrivacy(val storageKey: String) {
    ASK("ask"), ALLOW("allow"), LOCAL_ONLY("local_only");

    companion object {
        fun fromStorage(value: String?): LocalContentPrivacy =
            if (value == null) ALLOW else entries.firstOrNull { it.storageKey == value } ?: ASK
    }
}
