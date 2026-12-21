package io.github.aoguai.sesameag.model.modelFieldExt

import com.fasterxml.jackson.core.type.TypeReference
import io.github.aoguai.sesameag.entity.MapperEntity
import io.github.aoguai.sesameag.entity.OtherEntity
import io.github.aoguai.sesameag.model.ModelField
import io.github.aoguai.sesameag.model.SelectModelFieldFunc
import io.github.aoguai.sesameag.util.JsonUtil
import io.github.aoguai.sesameag.util.UnsupportedTaskStore
import java.util.LinkedHashSet

/**
 * 「无法自动完成 | 长期黑名单」列表字段。
 *
 * 与普通多选字段的区别：候选项与勾选状态都实时读 [UnsupportedTaskStore]，
 * 因此
 * 1. 列表内容 = 运行中真的命中「不支持rpc调用」这类不可用结果的任务，逐条累积；
 * 2. 长期有效，不会每天清空；
 * 3. 取消勾选 = 从长期黑名单移除，该任务下次执行会重新尝试（[UnsupportedTaskStore.dropEntry]）。
 *
 * 勾选状态不落配置，列表只有一个数据源，避免配置与存储两份数据互相打架。
 */
class UnsupportedTaskModelField(
    code: String,
    name: String,
    desc: String,
) : ModelField<MutableSet<String?>>(code, name, LinkedHashSet<String?>(), desc), SelectModelFieldFunc {

    /** 最近一次展示给界面的条目 id；只有它被取消勾选才算"用户手动移除"。 */
    private var served: Set<String> = emptySet()

    /** 最近一次返回给配置的 JSON；配置重载时回传同一份内容不算用户操作。 */
    private var lastServedJson: String? = null

    override fun getType(): String = "SELECT"

    override fun getExpandValue(): List<MapperEntity> {
        val entries = UnsupportedTaskStore.entries()
        value = LinkedHashSet<String?>(entries.map { it.id })
        served = entries.map { it.id }.toSet()
        // 展示文案带上命中原因（如"不支持rpc调用"），用户一眼知道为什么被拉黑。
        return entries.map { entry ->
            OtherEntity(entry.id, if (entry.meta.isBlank()) entry.display else "${entry.display}（${entry.meta}）")
        }
    }

    /** 不把列表内容写进配置，返回当前值只为界面正确显示勾选。 */
    override fun getConfigValue(): String? {
        val current = UnsupportedTaskStore.entries().map { it.id }
        if (current.isEmpty()) {
            lastServedJson = null
            return null
        }
        value = LinkedHashSet<String?>(current)
        served = current.toSet()
        val json = JsonUtil.formatJson(LinkedHashSet<String?>(current))
        lastServedJson = json
        return json
    }

    /**
     * 只处理"取消勾选"：把曾展示过、但这次没被保留的条目移出长期黑名单。
     *
     * 用 [served] 做差集，避免配置重新加载时把界面还没来得及展示的新增条目误删。
     */
    override fun setConfigValue(configValue: String?) {
        if (configValue.isNullOrBlank()) return
        // 配置重载会把上次保存的内容原样回传，那不是用户操作：直接忽略，
        // 否则刚在运行期新加入名单的条目会被当成"被取消勾选"而删掉。
        if (configValue == lastServedJson) return
        val kept = runCatching {
            JsonUtil.parseObject(configValue, object : TypeReference<LinkedHashSet<String?>>() {})
        }.getOrNull() ?: return
        served.filterNot { kept.contains(it) }.forEach { UnsupportedTaskStore.dropEntry(it) }
    }

    /**
     * 刻意不实现"整表清空"：长期名单被误清会让所有不可用任务重新跑一遍，
     * 反而增加风控暴露面。要恢复某条请逐个取消勾选。
     */
    override fun clear() = Unit

    override fun get(id: String?): Int? = if (UnsupportedTaskStore.containsEntry(id)) 1 else 0

    /** 列表由运行期自动维护，界面上的"新增"不产生效果。 */
    override fun add(id: String?, count: Int?) = Unit

    override fun remove(id: String?) {
        UnsupportedTaskStore.dropEntry(id)
    }

    override fun contains(id: String?): Boolean = UnsupportedTaskStore.containsEntry(id)
}
