package io.github.aoguai.sesameag.model.modelFieldExt

import com.fasterxml.jackson.core.type.TypeReference
import io.github.aoguai.sesameag.entity.MapperEntity
import io.github.aoguai.sesameag.entity.OtherEntity
import io.github.aoguai.sesameag.model.ModelField
import io.github.aoguai.sesameag.model.SelectModelFieldFunc
import io.github.aoguai.sesameag.util.JsonUtil
import io.github.aoguai.sesameag.util.RiskSkipStore
import java.util.LinkedHashSet

/**
 * 「业务限流 | 今日已跳过」列表字段。
 *
 * 与普通多选字段的关键区别：候选项和勾选状态**都不是**静态配置，
 * 而是实时读 [RiskSkipStore]。因此
 * 1. 首次打开列表是空的（今天还没被限流挡过）；
 * 2. 运行中真被 1009 挡住时，条目由 [RiskSkipStore.markSkipped] 自动加进来；
 * 3. 00:00 之后 [RiskSkipStore.ensureToday] 清空存储，列表自动变空；
 * 4. 用户取消勾选 = 今天恢复执行该任务（[RiskSkipStore.dropEntry]）。
 *
 * 勾选状态刻意不落配置：列表只有一个数据源，避免配置与存储两份数据互相打架。
 */
class RiskSkipTaskModelField(
    code: String,
    name: String,
    desc: String,
) : ModelField<MutableSet<String?>>(code, name, LinkedHashSet<String?>(), desc), SelectModelFieldFunc {

    /** 最近一次展示给界面的条目 id；只有它被取消勾选才算"用户手动移除"。 */
    private var served: Set<String> = emptySet()

    override fun getType(): String = "SELECT"

    override fun getExpandValue(): List<MapperEntity> {
        val entries = RiskSkipStore.todayEntries()
        // 勾选状态与列表内容保持强一致，界面打开即看到当前真实的跳过项。
        value = LinkedHashSet<String?>(entries.map { it.id })
        served = entries.map { it.id }.toSet()
        return entries.map { OtherEntity(it.id, it.display) }
    }

    /**
     * 配置里不保存列表内容，返回当前值只是为了界面能正确显示勾选。
     */
    override fun getConfigValue(): String? {
        val current = RiskSkipStore.todayEntries().map { it.id }
        if (current.isEmpty()) return null
        value = LinkedHashSet<String?>(current)
        served = current.toSet()
        return JsonUtil.formatJson(LinkedHashSet<String?>(current))
    }

    /**
     * 只处理"取消勾选"：把曾展示过、但这次没被保留的条目从今日跳过列表移除。
     *
     * 用 [served] 做差集而不是直接比对全量，是为了避免"配置重新加载"时
     * 把界面还没来得及展示的新增条目误删（那会造成当天反复重试同一接口）。
     */
    override fun setConfigValue(configValue: String?) {
        if (configValue.isNullOrBlank()) return
        val kept = runCatching {
            JsonUtil.parseObject(configValue, object : TypeReference<LinkedHashSet<String?>>() {})
        }.getOrNull() ?: return
        served.filterNot { kept.contains(it) }.forEach { RiskSkipStore.dropEntry(it) }
    }

    override fun clear() {
        RiskSkipStore.clearToday()
    }

    override fun get(id: String?): Int? = if (RiskSkipStore.containsEntry(id)) 1 else 0

    /** 列表由运行期自动维护，界面上的"新增"不产生效果。 */
    override fun add(id: String?, count: Int?) = Unit

    override fun remove(id: String?) {
        RiskSkipStore.dropEntry(id)
    }

    override fun contains(id: String?): Boolean = RiskSkipStore.containsEntry(id)
}
