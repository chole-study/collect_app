package com.lab.ringcollect.core.model.session

/** 戒指佩戴可行性（PRD §5.4）。 */
enum class WearFeasibility { OK, CONDITIONAL, NOT_ADVISED }

/** 活动目录分级（D18）。附加项显示在「常见」一节里。 */
enum class ActivityTier {
    /** A 级，选择器「核心」，默认展开。 */
    CORE,

    /** B 级，选择器「常见」。 */
    COMMON,

    /** 拉伸、柔韧：放在「常见」，并标「附加」。 */
    ADDON,

    /** C 级，选择器「可安排」。 */
    SCHEDULABLE,

    /** 被试自己添加的活动。 */
    CUSTOM,
}

/**
 * 运动类型目录条目。`activityTypeId` 一经发布不改含义，只能废弃（[deprecatedInVersion]）。
 * MET 是 Adult Compendium 的名义值，不是个体实测值。
 *
 * @property priorityRank v1 推荐的前 6 种为 1–6，其余 null。v2 选择器按 [tier] 分节，不再用这个字段排序。
 * @property v1Enabled 本条是否允许开始；游泳 12 暂不开放。
 * @property pickerListed 是否出现在选择器。id 6 留在目录里给旧会话用，选择器不列出。
 * @property streamsRequired 需要的数据流，如 `raw`、`hr1hz`、`step`、`acc_raw_offline`。
 */
data class ActivityType(
    val catalogVersion: Int,
    val activityTypeId: Int,
    val nameZh: String,
    val nameEn: String,
    val compendiumCode: String,
    val compendiumEdition: String = "2024",
    val metNominal: Double,
    val wearFeasibility: WearFeasibility,
    val wearHintZh: String?,
    val streamsRequired: Set<String>,
    val accRateHzMin: Int = 25,
    val minDurationSRecommended: Int,
    val maxDurationMin: Int = DEFAULT_EXERCISE_MAX_MIN,
    val ringProfile: RingProfile = RingProfile.EXERCISE_V1,
    val v1Enabled: Boolean,
    val priorityRank: Int? = null,
    val deprecatedInVersion: Int? = null,
    val tier: ActivityTier = ActivityTier.COMMON,
    val pickerListed: Boolean = true,
) {
    /** 选择器可以点选并开始。游泳列出但不可选；隐藏项与已删除的自定义活动不可选。 */
    val isSelectable: Boolean
        get() = pickerListed && v1Enabled && deprecatedInVersion == null

    companion object {
        /** 运动会话默认超时（PRD §10 FW-S1：运动 180 分钟）。 */
        const val DEFAULT_EXERCISE_MAX_MIN = 180
    }
}

/**
 * 运动类型目录 v1（PRD §5.4）。内置在 App，随版本发布；变更必须升版并保留旧 id 含义。
 * 界面排序：推荐的 6 种（步行、跑步、室内单车、有氧操/舞蹈、瑜伽、静坐）排前面，其余按 id。
 * 新会话用 [ActivityCatalogV2]。本对象只给目录版本为 1 的旧会话对照。
 */
object ActivityCatalogV1 {
    const val VERSION = 1

    private val RAW_HR = setOf("raw", "hr1hz")
    private val RAW_HR_STEP = setOf("raw", "hr1hz", "step")

    val all: List<ActivityType> = listOf(
        ActivityType(
            VERSION, 1, "步行（中速，约 4.5–5.5 km/h）", "Walking, moderate pace (2.8–3.4 mph)", "17190", metNominal = 3.8,
            wearFeasibility = WearFeasibility.OK, wearHintZh = null, streamsRequired = RAW_HR_STEP,
            minDurationSRecommended = 600, v1Enabled = true, priorityRank = 1,
        ),
        ActivityType(
            VERSION, 2, "快走（约 5.6–6.3 km/h）", "Brisk walking (3.5–3.9 mph)", "17200", metNominal = 4.8,
            wearFeasibility = WearFeasibility.OK, wearHintZh = null, streamsRequired = RAW_HR_STEP,
            minDurationSRecommended = 600, v1Enabled = true,
        ),
        ActivityType(
            VERSION, 3, "跑步 / 慢跑（自选配速）", "Jogging, general, self-selected pace", "12020", metNominal = 7.5,
            wearFeasibility = WearFeasibility.OK, wearHintZh = null, streamsRequired = RAW_HR_STEP,
            minDurationSRecommended = 600, v1Enabled = true, priorityRank = 2,
        ),
        ActivityType(
            VERSION, 4, "室内固定自行车", "Bicycling, stationary, general", "01200", metNominal = 6.8,
            wearFeasibility = WearFeasibility.OK, wearHintZh = "握把可能轻微挤压戒指，请保持手腕放松。", streamsRequired = RAW_HR,
            minDurationSRecommended = 900, v1Enabled = true, priorityRank = 3,
        ),
        ActivityType(
            VERSION, 5, "户外骑行（自选中等配速）", "Bicycling, self-selected moderate pace", "01016", metNominal = 7.0,
            wearFeasibility = WearFeasibility.OK, wearHintZh = "握把有振动；骑行时请勿看手机，注意安全。", streamsRequired = RAW_HR,
            minDurationSRecommended = 900, v1Enabled = true,
        ),
        ActivityType(
            VERSION, 6, "有氧操 / 舞蹈（低冲击）", "Aerobic dance, low impact, moderate effort", "02005", metNominal = 4.8,
            wearFeasibility = WearFeasibility.OK, wearHintZh = null, streamsRequired = RAW_HR,
            minDurationSRecommended = 900, v1Enabled = true, priorityRank = 4,
        ),
        ActivityType(
            VERSION, 7, "瑜伽（哈他）", "Yoga, Hatha", "02150", metNominal = 2.3,
            wearFeasibility = WearFeasibility.OK, wearHintZh = "手撑地时戒指会受压，请留意佩戴位置。", streamsRequired = RAW_HR,
            minDurationSRecommended = 900, v1Enabled = true, priorityRank = 5,
        ),
        ActivityType(
            VERSION, 8, "力量训练（多动作，每组 8–15 次）", "Resistance training, multiple exercises, 8–15 reps", "02054", metNominal = 3.5,
            wearFeasibility = WearFeasibility.CONDITIONAL,
            wearHintZh = "握持器械会挤压并磨损戒指，建议戴在不持握重物的那只手；不要为了采集而冒损坏风险，摘下请同时添加“未佩戴”记录。",
            streamsRequired = RAW_HR, minDurationSRecommended = 1200, v1Enabled = true,
        ),
        ActivityType(
            VERSION, 9, "爬楼梯", "Stair climbing, general", "17131", metNominal = 6.8,
            wearFeasibility = WearFeasibility.OK, wearHintZh = "扶栏时避免磕碰戒指。", streamsRequired = RAW_HR_STEP,
            minDurationSRecommended = 180, v1Enabled = true,
        ),
        ActivityType(
            VERSION, 10, "家务（一般打扫）", "Cleaning, house, general, moderate effort", "05030", metNominal = 3.3,
            wearFeasibility = WearFeasibility.CONDITIONAL,
            wearHintZh = "接触水和清洁剂前请先摘下戒指，并确认防水与耐腐蚀。", streamsRequired = RAW_HR_STEP,
            minDurationSRecommended = 600, v1Enabled = true,
        ),
        ActivityType(
            VERSION, 11, "静坐（办公 / 阅读 / 看手机）", "Sitting tasks, light effort (office/desk work)", "11580", metNominal = 1.5,
            wearFeasibility = WearFeasibility.OK, wearHintZh = null, streamsRequired = RAW_HR,
            minDurationSRecommended = 900, v1Enabled = true, priorityRank = 6,
        ),
        ActivityType(
            VERSION, 12, "游泳（蛙泳/自由泳，休闲配速）", "Swimming laps, freestyle, slow, recreational", "18240", metNominal = 5.8,
            wearFeasibility = WearFeasibility.NOT_ADVISED,
            wearHintZh = "取决于防水等级（待硬件确认）；水下蓝牙不通，暂不开放。",
            streamsRequired = setOf("acc_raw_offline", "hr1hz"), minDurationSRecommended = 900, v1Enabled = false,
        ),
    )

    fun find(typeId: Int): ActivityType? = all.firstOrNull { it.activityTypeId == typeId }

    /** 可选择的类型：只含开放的、未废弃的；推荐的 6 种按 rank 排前，其余按 id。 */
    fun selectable(): List<ActivityType> =
        all.filter { it.v1Enabled && it.deprecatedInVersion == null }
            .sortedWith(compareBy<ActivityType> { it.priorityRank ?: Int.MAX_VALUE }.thenBy { it.activityTypeId })
}

/**
 * 活动目录 v2（D18）。id 1–12 的名称与 v1 相同；id 6 不进选择器。
 * 新类型 13–34。自定义活动 id 从 [CUSTOM_ID_MIN] 起，不占用 1–34。
 * D 级（滑雪、冲浪等）不在本目录里。
 */
object ActivityCatalogV2 {
    const val VERSION = 2

    /** 自定义活动的最小 id。1–34 留给内置类型。 */
    const val CUSTOM_ID_MIN = 35

    const val CUSTOM_NAME_MAX = 20

    /** 选择器里游泳这一行的说明。 */
    const val UNAVAILABLE_LABEL = "暂不可选"

    /** 拉伸、柔韧在「常见」节里的标记。 */
    const val ADDON_LABEL = "附加"

    private val RAW_HR = setOf("raw", "hr1hz")
    private val RAW_HR_STEP = setOf("raw", "hr1hz", "step")

    val CORE_ORDER = listOf(1, 3, 4, 5, 13, 8, 9)
    val COMMON_ORDER = listOf(14, 15, 16, 17, 18, 7, 19, 20, 21, 10, 11, 2, 22, 23)
    val SCHEDULED_ORDER = listOf(24, 25, 26, 27, 12, 28, 29, 30, 31, 32, 33, 34)

    val all: List<ActivityType> = listOf(
        fromV1(1, ActivityTier.CORE),
        fromV1(2, ActivityTier.COMMON),
        fromV1(3, ActivityTier.CORE),
        fromV1(4, ActivityTier.CORE),
        fromV1(5, ActivityTier.CORE),
        fromV1(6, ActivityTier.COMMON, listed = false),
        fromV1(7, ActivityTier.COMMON),
        fromV1(8, ActivityTier.CORE),
        fromV1(9, ActivityTier.CORE),
        fromV1(10, ActivityTier.COMMON),
        fromV1(11, ActivityTier.COMMON),
        fromV1(12, ActivityTier.SCHEDULABLE),
        built(13, "徒步", "Hiking, cross country", "17080", 6.0, ActivityTier.CORE, RAW_HR_STEP, 600),
        built(14, "椭圆机", "Elliptical trainer, moderate effort", "02048", 5.0, ActivityTier.COMMON, RAW_HR, 600),
        built(
            15, "划船", "Rowing, stationary, moderate effort", "02071", 7.0, ActivityTier.COMMON, RAW_HR, 600,
            hint = "握把可能挤压戒指，请保持手腕放松。",
        ),
        built(16, "羽毛球", "Badminton, social, general", "15020", 5.5, ActivityTier.COMMON, RAW_HR, 600),
        built(17, "乒乓球", "Table tennis", "15660", 4.0, ActivityTier.COMMON, RAW_HR, 600),
        built(18, "篮球", "Basketball, general", "15050", 6.5, ActivityTier.COMMON, RAW_HR, 600),
        built(19, "舞蹈", "Dance, general", "03010", 5.0, ActivityTier.COMMON, RAW_HR, 900),
        built(20, "健身课程", "Aerobic class, general", "02010", 7.3, ActivityTier.COMMON, RAW_HR, 900),
        built(21, "核心训练", "Calisthenics, moderate effort", "02020", 3.8, ActivityTier.COMMON, RAW_HR, 600),
        built(22, "拉伸", "Stretching, mild", "02101", 2.3, ActivityTier.ADDON, RAW_HR, 300),
        built(23, "柔韧训练", "Flexibility exercise, general", "02102", 2.5, ActivityTier.ADDON, RAW_HR, 300),
        built(24, "网球", "Tennis, general", "15675", 7.3, ActivityTier.SCHEDULABLE, RAW_HR, 600),
        built(25, "匹克球", "Pickleball, general", "15580", 6.0, ActivityTier.SCHEDULABLE, RAW_HR, 600),
        built(26, "排球", "Volleyball, general", "15010", 4.0, ActivityTier.SCHEDULABLE, RAW_HR, 600),
        built(27, "足球", "Soccer, casual, general", "15610", 7.0, ActivityTier.SCHEDULABLE, RAW_HR, 600),
        built(28, "高强度间歇", "High-intensity interval training", "02040", 8.0, ActivityTier.SCHEDULABLE, RAW_HR, 600),
        built(29, "交叉训练", "Cross training, general", "02035", 5.5, ActivityTier.SCHEDULABLE, RAW_HR, 600),
        built(
            30, "壶铃", "Kettlebell, general", "02050", 6.0, ActivityTier.SCHEDULABLE, RAW_HR, 600,
            wear = WearFeasibility.CONDITIONAL,
            hint = "握持壶铃会挤压戒指，建议戴在不持握的那只手；摘下时请登记未佩戴。",
        ),
        built(31, "普拉提", "Pilates, general", "02105", 3.0, ActivityTier.SCHEDULABLE, RAW_HR, 900),
        built(
            32, "拳击", "Boxing, punching bag", "15110", 5.5, ActivityTier.SCHEDULABLE, RAW_HR, 600,
            wear = WearFeasibility.CONDITIONAL,
            hint = "出拳和缠手会碰到戒指，建议戴在不击打的那只手；摘下时请登记未佩戴。",
        ),
        built(
            33, "武术", "Martial arts, general", "15450", 5.3, ActivityTier.SCHEDULABLE, RAW_HR, 600,
            wear = WearFeasibility.CONDITIONAL,
            hint = "抓握和对打会挤压戒指，建议戴在不持握的那只手；摘下时请登记未佩戴。",
        ),
        built(34, "蹦床", "Trampoline, moderate", "15700", 3.5, ActivityTier.SCHEDULABLE, RAW_HR, 600),
    )

    fun find(typeId: Int): ActivityType? = all.firstOrNull { it.activityTypeId == typeId }

    /** 选择器里的内置项：含游泳，不含 id 6。 */
    fun pickerBuiltIns(): List<ActivityType> = all.filter { it.pickerListed }

    fun custom(id: Int, nameZh: String): ActivityType = ActivityType(
        catalogVersion = VERSION,
        activityTypeId = id,
        nameZh = nameZh.trim(),
        nameEn = nameZh.trim(),
        compendiumCode = "CUSTOM",
        metNominal = 0.0,
        wearFeasibility = WearFeasibility.OK,
        wearHintZh = null,
        streamsRequired = RAW_HR,
        minDurationSRecommended = 600,
        v1Enabled = true,
        tier = ActivityTier.CUSTOM,
        pickerListed = true,
    )

    fun nextCustomId(existingIds: Iterable<Int>): Int {
        val maxCustom = existingIds.filter { it >= CUSTOM_ID_MIN }.maxOrNull()
        return (maxCustom ?: (CUSTOM_ID_MIN - 1)) + 1
    }

    fun normalizeCustomName(raw: String): String? {
        val name = raw.trim().replace('\n', ' ').replace('\r', ' ')
        if (name.isEmpty() || name.length > CUSTOM_NAME_MAX) return null
        return name
    }

    /** 按分节顺序取出仍在 [types] 里的内置项。 */
    fun ordered(order: List<Int>, types: List<ActivityType>): List<ActivityType> {
        val byId = types.associateBy { it.activityTypeId }
        return order.mapNotNull { byId[it] }
    }

    fun matches(type: ActivityType, query: String): Boolean {
        val q = query.trim()
        return q.isEmpty() || type.nameZh.contains(q, ignoreCase = true)
    }

    fun arrange(types: List<ActivityType>, query: String, recentIds: List<Int>): ActivityPickerSections {
        fun shown(list: List<ActivityType>) = list.filter { matches(it, query) }
        val byId = types.associateBy { it.activityTypeId }
        return ActivityPickerSections(
            recent = recentIds.mapNotNull { byId[it] }.filter { it.isSelectable && matches(it, query) }.distinctBy { it.activityTypeId }.take(3),
            core = shown(ordered(CORE_ORDER, types)),
            common = shown(ordered(COMMON_ORDER, types)),
            scheduled = shown(ordered(SCHEDULED_ORDER, types)),
            custom = shown(types.filter { it.tier == ActivityTier.CUSTOM && it.deprecatedInVersion == null }.sortedBy { it.activityTypeId }),
        )
    }

    /** 最近用过的类型：不含放弃的会话，最多 3 个不同 id，且现在仍可选。 */
    fun recentTypeIds(sessions: List<CollectionSession>, selectableIds: Set<Int>): List<Int> =
        sessions.asSequence()
            .filter { it.kind == SessionKind.EXERCISE && !it.deleted && it.status != SessionStatus.DISCARDED }
            .sortedByDescending { it.startUtcMs }
            .mapNotNull { it.activityTypeId }
            .distinct()
            .filter { it in selectableIds }
            .take(3)
            .toList()

    private fun fromV1(id: Int, tier: ActivityTier, listed: Boolean = true): ActivityType {
        val src = ActivityCatalogV1.find(id) ?: error("v1 缺少类型 $id")
        return src.copy(catalogVersion = VERSION, tier = tier, pickerListed = listed)
    }

    private fun built(
        id: Int,
        nameZh: String,
        nameEn: String,
        code: String,
        met: Double,
        tier: ActivityTier,
        streams: Set<String>,
        minDurationS: Int,
        wear: WearFeasibility = WearFeasibility.OK,
        hint: String? = null,
    ) = ActivityType(
        catalogVersion = VERSION,
        activityTypeId = id,
        nameZh = nameZh,
        nameEn = nameEn,
        compendiumCode = code,
        metNominal = met,
        wearFeasibility = wear,
        wearHintZh = hint,
        streamsRequired = streams,
        minDurationSRecommended = minDurationS,
        v1Enabled = true,
        tier = tier,
    )
}

data class ActivityPickerSections(
    val recent: List<ActivityType>,
    val core: List<ActivityType>,
    val common: List<ActivityType>,
    val scheduled: List<ActivityType>,
    val custom: List<ActivityType>,
)
