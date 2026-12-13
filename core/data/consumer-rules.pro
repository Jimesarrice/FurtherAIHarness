# core/data 的消费方混淆规则。
#
# Room 生成的 *_Impl 由 Room 自己按反射装配，Hilt 的 @Module/@InstallIn 在编译期已展开，
# 二者都不需要额外 keep。实体类被 Room 按字段名映射，保留字段名即可。
-keepclassmembers class dev.aiharness.core.data.db.**Entity {
    <fields>;
}