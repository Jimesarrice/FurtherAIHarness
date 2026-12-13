package dev.aiharness.device

/** Routing is independent of approval mode; automatic routing never uploads sensitive/unknown contents. */
object ParsePolicy {
    fun usesCloud(engine:String,route:String,sensitive:Boolean):Boolean {
        require(engine in setOf("local","cloud","auto")){"未知解析引擎"}
        return engine=="cloud" || engine=="auto" && route=="cloud_allowed" && !sensitive
    }
}
