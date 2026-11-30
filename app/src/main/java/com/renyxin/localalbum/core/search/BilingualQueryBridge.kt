package com.renyxin.localalbum.core.search

/**
 * 离线中英语义查询桥接器。
 *
 * EVA02-CLIP / MobileCLIP 等无审查跨模态模型以英文图文对为主训练，对纯中文词元（CLIP BPE 拆分为
 * UTF-8 字节序列）理解较弱。本桥接器完全离线、零模型开销，通过贪心最长匹配将中文自然语言查询
 * 翻译并扩展为高质量英文 CLIP 提示词，同时保留原查询中的英文单词、数字与专有名词。
 *
 * 全面覆盖现实摄影场景与二次元插画 / 漫画 / Cosplay / AIGC 常见描述词，不引入任何内容审查或过滤。
 */
object BilingualQueryBridge {

    data class TranslationResult(
        val original: String,
        val englishPrompt: String,
        val matchedTerms: List<String>,
        val hasCjk: Boolean,
    )

    private val CJK_REGEX = Regex("[\\u4E00-\\u9FFF\\u3040-\\u30FF\\u3400-\\u4DBF]")

    /** 按中文短语长度降序排列的离线词典（最长词优先切分，避免短词截断复合词）。 */
    private val PHRASE_MAP: LinkedHashMap<String, String> = linkedMapOf(
        // ---- 复合高频摄影与场景短语 ----
        "海边日落" to "beach sunset ocean twilight",
        "海上日出" to "ocean sunrise beach dawn",
        "城市夜景" to "city night skyline neon lights",
        "赛博朋克" to "cyberpunk neon futuristic city",
        "蒸汽朋克" to "steampunk brass gears retrofuturistic",
        "蓝天白云" to "blue sky white clouds clear day",
        "二次元少女" to "anime girl illustration",
        "二次元美女" to "anime girl beautiful illustration",
        "动漫少女" to "anime girl character illustration",
        "二次元" to "anime 2D illustration artwork",
        "聊天记录" to "chat messages conversation screenshot",
        "微信截图" to "wechat chat screenshot phone interface",
        "手机截图" to "mobile phone screen capture screenshot",
        "屏幕截图" to "screen capture screenshot interface",
        "白发红瞳" to "white hair red eyes",
        "银发红瞳" to "silver hair red eyes",
        "黑长直" to "long straight black hair",
        "双马尾" to "twintails twin tails hairstyle",
        "单马尾" to "ponytail hairstyle",
        "水手服" to "japanese sailor school uniform",
        "女仆装" to "maid outfit costume apron",
        "洛丽塔" to "lolita fashion frilly dress",
        "连衣裙" to "dress one-piece gown",
        "比基尼" to "bikini swimwear beachwear",
        "游泳衣" to "swimsuit swimwear",
        "毕业照" to "graduation photo gown ceremony",
        "结婚照" to "wedding photo bride groom",
        "证件照" to "ID portrait headshot photo",
        "全家福" to "family group portrait photo",
        "大合照" to "group photo many people",
        "身份证" to "identity card document",
        "银行卡" to "bank credit card",
        "二维码" to "QR code barcode scan",
        "登机牌" to "boarding pass flight ticket",
        "电影票" to "movie cinema ticket",
        "火车票" to "train rail ticket",
        "快递单" to "shipping package label receipt",
        "购物小票" to "shopping receipt bill paper",
        "水墨画" to "chinese ink wash painting sumi-e",
        "像素画" to "pixel art retro 8-bit sprite",
        "手办模型" to "anime figurine pvc statue collectible",
        "咖啡厅" to "cafe coffee shop interior",
        "图书馆" to "library bookshelves reading room",
        "游乐场" to "amusement theme park ferris wheel",
        "动物园" to "zoo wildlife animals",
        "水族馆" to "aquarium fish underwater tank",
        "向日葵" to "sunflower yellow flowers field",
        "郁金香" to "tulip colorful flowers",
        "薰衣草" to "lavender purple flower field",
        "布偶猫" to "ragdoll fluffy cat pet",
        "哈士奇" to "husky dog pet",
        "拉布拉多" to "labrador retriever dog",
        "金毛犬" to "golden retriever dog",
        "摩托车" to "motorcycle motorbike",
        "自行车" to "bicycle bike cycling",
        "笔记本电脑" to "laptop computer notebook screen",
        "游戏机" to "gaming console controller",
        "冰淇淋" to "ice cream dessert cone",
        "巧克力" to "chocolate sweet dessert",
        "甜甜圈" to "donut doughnut pastry",
        "三明治" to "sandwich bread lunch",
        "意大利面" to "spaghetti pasta italian food",
        "小龙虾" to "crayfish spicy seafood dish",
        "红烧肉" to "braised pork chinese dish",
        "珍珠奶茶" to "bubble tea boba milk tea",
        "气泡水" to "sparkling soda drink",
        "3D渲染" to "3D CG computer graphics render",
        "AI绘画" to "AI generated digital artwork illustration",
        "黑白漫" to "black and white manga comic page",
        "赛璐璐" to "cel shaded anime illustration",
        "厚涂" to "impasto painterly digital illustration",
        "线稿" to "lineart monochrome drawing sketch",
        "立绘" to "character standing full body anime art",
        "同人图" to "fanart anime character illustration",
        "漫画页" to "manga comic panels page",
        "美少女" to "pretty anime young girl",
        "魔法少女" to "magical girl anime fantasy",
        "兽耳娘" to "kemonomimi animal ears anime girl",

        // ---- 双字/三字自然与风景 ----
        "风景" to "scenic landscape nature view",
        "自然" to "nature outdoor scenery",
        "海边" to "seaside beach ocean coast",
        "海滩" to "sandy beach ocean waves",
        "沙滩" to "sandy beach seashore",
        "大海" to "ocean sea blue water",
        "海洋" to "ocean underwater sea",
        "日落" to "sunset orange sky dusk",
        "夕阳" to "sunset golden hour sun",
        "晚霞" to "evening sunset glowing clouds",
        "日出" to "sunrise morning dawn sky",
        "朝霞" to "morning sunrise clouds",
        "雪山" to "snowy mountain peaks alpine",
        "高山" to "high mountain peak landscape",
        "山脉" to "mountain range scenic valley",
        "爬山" to "hiking mountain trail outdoor",
        "森林" to "forest dense green trees woods",
        "树林" to "woods trees forest sunlight",
        "草原" to "grassland meadow green prairie",
        "草地" to "green grass lawn park",
        "湖泊" to "lake calm water reflection",
        "河流" to "river stream water nature",
        "瀑布" to "waterfall cascading water",
        "溪流" to "creek mountain stream water",
        "沙漠" to "desert sand dunes arid",
        "星空" to "starry night sky milky way stars",
        "银河" to "milky way galaxy night sky",
        "极光" to "aurora borealis northern lights",
        "月亮" to "moon full moon night sky",
        "太阳" to "sun bright sunlight",
        "蓝天" to "blue sky sunny weather",
        "白云" to "white fluffy clouds sky",
        "乌云" to "dark storm clouds overcast",
        "下雨" to "rain rainy wet street raindrops",
        "雨天" to "rainy day umbrella wet",
        "下雪" to "snowfall winter snow white",
        "雪景" to "winter snow landscape snowy",
        "彩虹" to "rainbow colorful sky",
        "樱花" to "cherry blossoms sakura pink flowers",
        "玫瑰" to "rose red flower petals",
        "荷花" to "lotus flower pond",
        "梅花" to "plum blossom winter flower",
        "花朵" to "blooming flowers floral macro",
        "花园" to "flower garden plants",
        "植物" to "green plants leaves botanical",
        "盆栽" to "potted indoor plant succulent",
        "秋叶" to "autumn fall orange leaves",
        "枫叶" to "red maple leaves autumn",
        "春天" to "spring blooming green fresh",
        "夏天" to "summer bright sunny",
        "秋天" to "autumn golden fall foliage",
        "冬天" to "winter cold snow",

        // ---- 城市、建筑与室内 ----
        "夜景" to "night view illuminated lights dark sky",
        "霓虹" to "neon glowing lights night",
        "城市" to "city urban buildings skyline",
        "街道" to "street urban road sidewalk",
        "古镇" to "ancient traditional town architecture",
        "建筑" to "architecture building facade",
        "高楼" to "skyscraper tall modern building",
        "教堂" to "church cathedral gothic architecture",
        "寺庙" to "temple shrine traditional architecture",
        "城堡" to "castle medieval fortress palace",
        "桥梁" to "bridge river architecture",
        "公园" to "city park trees walking path",
        "室内" to "indoor room interior",
        "户外" to "outdoor outside daylight",
        "卧室" to "bedroom bed interior room",
        "客厅" to "living room sofa interior",
        "厨房" to "kitchen cooking interior",
        "教室" to "classroom school desks chalkboard",
        "办公室" to "office desk computer workspace",
        "书桌" to "study desk setup keyboard monitor",
        "桌面" to "desk setup workspace table",
        "窗户" to "window sunlight curtains view",
        "阳台" to "balcony terrace view",
        "旅行" to "travel vacation sightseeing",
        "旅游" to "travel tourism landmark",
        "度假" to "vacation resort holiday",
        "露营" to "camping tent outdoor bonfire",

        // ---- 人物、姿态与服饰 ----
        "人像" to "portrait person face photo",
        "肖像" to "portrait close-up person",
        "自拍" to "selfie camera face portrait",
        "合照" to "group photo friends together",
        "合影" to "group portrait people together",
        "情侣" to "couple lovers romance two people",
        "婚礼" to "wedding bride wedding dress",
        "婚纱" to "white wedding dress bridal gown",
        "毕业" to "graduation university ceremony",
        "小孩" to "child kid young boy girl",
        "儿童" to "children kids playing",
        "婴儿" to "baby infant newborn",
        "老人" to "elderly senior person",
        "美女" to "beautiful woman female portrait",
        "帅哥" to "handsome man male portrait",
        "少女" to "young girl female",
        "少年" to "young boy male",
        "御姐" to "mature elegant anime woman",
        "萝莉" to "cute young anime girl",
        "正太" to "young anime boy",
        "背影" to "back view person seen from behind",
        "侧脸" to "side profile face view",
        "特写" to "close-up macro detail shot",
        "全身" to "full body standing shot",
        "半身" to "upper body waist-up portrait",
        "微笑" to "smiling happy expression",
        "大笑" to "laughing joyful expression",
        "汉服" to "hanfu traditional chinese clothing robe",
        "和服" to "kimono traditional japanese clothing",
        "浴衣" to "yukata japanese summer kimono",
        "旗袍" to "qipao cheongsam chinese dress",
        "校服" to "school uniform student outfit",
        "制服" to "uniform outfit costume",
        "西装" to "business suit blazer tie",
        "泳装" to "swimsuit swimwear pool beach",
        "裙子" to "skirt dress fashion",
        "卫衣" to "hoodie sweatshirt casual wear",
        "外套" to "jacket coat outerwear",
        "黑丝" to "black pantyhose stockings tights",
        "白丝" to "white stockings tights socks",
        "眼镜" to "glasses eyeglasses spectacles",
        "墨镜" to "sunglasses shades",
        "耳机" to "headphones earphones",
        "帽子" to "hat cap headwear",
        "口罩" to "face mask",
        "假发" to "cosplay wig colorful hair",
        "漫展" to "anime convention cosplay event",
        "白发" to "white hair silver hair",
        "银发" to "silver white hair",
        "黑发" to "black dark hair",
        "金发" to "blonde golden yellow hair",
        "红发" to "red crimson hair",
        "蓝发" to "blue hair",
        "粉发" to "pink hair",
        "紫发" to "purple violet hair",
        "绿发" to "green hair",
        "长发" to "long hair flowing",
        "短发" to "short hair bob cut",
        "红瞳" to "red eyes",
        "蓝瞳" to "blue eyes",
        "异瞳" to "heterochromia different colored eyes",

        // ---- 插画、动漫、艺术风格 ----
        "动漫" to "anime style artwork character",
        "动画" to "anime animation frame art",
        "插画" to "digital illustration artwork painting",
        "原画" to "concept art key visual illustration",
        "同人" to "fanart illustration",
        "壁纸" to "wallpaper scenic artistic background",
        "头像" to "avatar profile picture portrait",
        "漫画" to "manga comic drawing panels",
        "条漫" to "vertical webtoon comic strip",
        "四格" to "4-koma comic strip",
        "素描" to "pencil sketch charcoal drawing",
        "速写" to "quick sketch line drawing",
        "水彩" to "watercolor painting soft illustration",
        "油画" to "oil painting canvas fine art",
        "国风" to "traditional chinese aesthetic painting",
        "古风" to "ancient chinese style aesthetic",
        "奇幻" to "fantasy magical epic art",
        "科幻" to "sci-fi futuristic space technology",
        "废土" to "post-apocalyptic wasteland ruins",
        "机甲" to "mecha robot gundam sci-fi armor",
        "高达" to "gundam mecha robot",
        "魔法" to "magic glowing spells fantasy",
        "天使" to "angel white wings halo fantasy",
        "恶魔" to "demon horns dark wings fantasy",
        "精灵" to "elf pointed ears fantasy forest",
        "猫耳" to "cat ears nekomimi anime",
        "狐耳" to "fox ears kitsune anime",
        "兽耳" to "animal ears kemonomimi",
        "骑士" to "knight armor sword medieval",
        "巫女" to "japanese shrine maiden miko outfit",
        "魔女" to "witch hat magic cloak",
        "女仆" to "maid uniform frills",
        "偶像" to "idol stage concert performance",
        "战士" to "warrior fighter armor weapon",
        "手办" to "anime figurine statue toy model",
        "模型" to "scale model kit figurine",
        "海报" to "poster graphic design typography",
        "封面" to "book album cover art",
        "写实" to "photorealistic realistic lighting",

        // ---- 美食与饮品 ----
        "美食" to "delicious food meal dish plate",
        "食物" to "food eating dish",
        "早餐" to "breakfast morning meal eggs toast",
        "午餐" to "lunch meal plate",
        "晚餐" to "dinner evening meal table",
        "火锅" to "hot pot spicy soup broth",
        "烧烤" to "barbecue BBQ grilled skewers",
        "烤肉" to "grilled meat yakiniku BBQ",
        "拉面" to "ramen noodles soup bowl",
        "面条" to "noodles bowl asian food",
        "米饭" to "rice bowl meal",
        "寿司" to "sushi japanese seafood rolls",
        "刺身" to "sashimi raw fish japanese food",
        "日料" to "japanese cuisine bento ramen sushi",
        "披萨" to "pizza cheese slices italian food",
        "汉堡" to "hamburger burger fries",
        "炸鸡" to "fried chicken crispy food",
        "牛排" to "grilled steak beef plate",
        "海鲜" to "seafood shrimp crab fish dish",
        "蛋糕" to "cake birthday pastry dessert",
        "甜点" to "sweet dessert cake pastry",
        "甜品" to "dessert sweet pudding pastry",
        "面包" to "bread bakery croissant pastry",
        "水果" to "fresh fruit colorful bowl",
        "草莓" to "red strawberries fruit",
        "西瓜" to "watermelon fruit summer",
        "苹果" to "red apple fruit",
        "奶茶" to "milk tea boba cup drink",
        "咖啡" to "coffee latte espresso cup",
        "红酒" to "red wine glass bottle",
        "啤酒" to "beer glass mug drink",
        "饮料" to "cold drink beverage glass",

        // ---- 动物与宠物 ----
        "宠物" to "cute pet animal companion",
        "猫咪" to "cute cat kitten feline",
        "小猫" to "cute kitten baby cat",
        "橘猫" to "orange tabby ginger cat",
        "黑猫" to "black cat feline",
        "白猫" to "white fluffy cat",
        "狗狗" to "cute dog puppy canine",
        "小狗" to "cute puppy small dog",
        "柴犬" to "shiba inu dog",
        "柯基" to "corgi dog",
        "金毛" to "golden retriever dog",
        "动物" to "animal wildlife creature",
        "蝴蝶" to "butterfly colorful insect macro",
        "兔子" to "cute rabbit bunny",
        "仓鼠" to "cute hamster small rodent",
        "熊猫" to "giant panda bear",
        "老虎" to "tiger big cat wildlife",
        "狮子" to "lion wildlife",
        "恐龙" to "dinosaur prehistoric creature",

        // ---- 交通、数码与物品 ----
        "汽车" to "car automobile vehicle",
        "跑车" to "sports car supercar vehicle",
        "火车" to "train railway locomotive",
        "高铁" to "high-speed bullet train",
        "地铁" to "subway metro train station",
        "飞机" to "airplane aircraft jet sky",
        "轮船" to "ship boat ocean vessel",
        "帆船" to "sailboat yacht ocean",
        "电脑" to "computer monitor desktop pc",
        "手机" to "smartphone mobile phone",
        "键盘" to "mechanical keyboard computer desk",
        "相机" to "camera lens photography gear",
        "乐高" to "lego bricks building blocks toy",
        "乐器" to "musical instrument",
        "吉他" to "guitar musical instrument",
        "钢琴" to "piano keyboard music",
        "运动" to "sports athletic action exercise",
        "篮球" to "basketball sports court",
        "足球" to "soccer football sports field",
        "游泳" to "swimming pool water sports",
        "滑雪" to "skiing snowboard winter sport",
        "健身" to "gym fitness workout exercise",

        // ---- 文档、截图与学习 ----
        "截图" to "screenshot phone computer screen UI",
        "截屏" to "screen capture screenshot UI",
        "微信" to "wechat chat app screenshot",
        "网页" to "web page browser website screenshot",
        "文档" to "document paper text page",
        "合同" to "contract formal paper document",
        "发票" to "invoice tax receipt document",
        "收据" to "receipt paper bill",
        "小票" to "printed receipt paper slip",
        "名片" to "business card contact card",
        "笔记" to "handwritten notes notebook paper",
        "白板" to "whiteboard writing diagram classroom",
        "黑板" to "blackboard chalkboard classroom",
        "课件" to "presentation slide lecture screen",
        "书籍" to "book pages library reading",
        "书本" to "open book text pages",
        "杂志" to "magazine print layout",
        "地图" to "map navigation geography",
        "日历" to "calendar schedule dates",
        "表格" to "table spreadsheet chart data",
        "代码" to "programming source code computer screen",
        "屏幕" to "computer monitor screen display",

        // ---- 色彩、光影与氛围 ----
        "红色" to "red crimson color",
        "蓝色" to "blue azure color",
        "绿色" to "green emerald color",
        "黄色" to "yellow golden color",
        "紫色" to "purple violet color",
        "粉色" to "pink pastel rose color",
        "黑色" to "black dark monochrome",
        "白色" to "white bright clean",
        "金色" to "golden gold metallic",
        "黑白" to "black and white monochrome grayscale",
        "复古" to "vintage retro film aesthetic",
        "胶片" to "analog film photography grain",
        "逆光" to "backlit rim lighting glowing sunlight",
        "光影" to "dramatic lighting shadows sunbeams",
        "梦幻" to "dreamy ethereal glowing aesthetic",
        "唯美" to "aesthetic beautiful soft lighting",
        "可爱" to "cute kawaii adorable",
        "帅气" to "cool stylish handsome",
        "暗黑" to "dark gothic moody shadows",
        "极简" to "minimalist clean simple composition",
        "微距" to "macro close-up photography shallow depth",

        // ---- 单字兜底（放于长词之后） ----
        "猫" to "cat",
        "狗" to "dog",
        "鸟" to "bird",
        "鱼" to "fish",
        "马" to "horse",
        "鹿" to "deer",
        "龙" to "dragon",
        "花" to "flower",
        "树" to "tree",
        "山" to "mountain",
        "海" to "sea ocean",
        "湖" to "lake",
        "河" to "river",
        "雪" to "snow",
        "雨" to "rain",
        "云" to "cloud",
        "天" to "sky",
        "夜" to "night",
        "光" to "light",
        "车" to "car",
        "船" to "boat",
        "书" to "book",
        "剑" to "sword",
        "刀" to "katana blade",
        "枪" to "gun firearm",
        "茶" to "tea",
        "酒" to "wine alcohol",
        "水" to "water",
        "火" to "fire flames",
        "人" to "person",
        "女" to "woman girl",
        "男" to "man boy",
        "画" to "artwork painting",
        "图" to "image",
        "照" to "photo",
    )

    private val SORTED_KEYS: List<String> = PHRASE_MAP.keys.sortedByDescending { it.length }
    private val MAX_KEY_LEN: Int = SORTED_KEYS.firstOrNull()?.length ?: 1

    /** 判断文本是否包含 CJK 字符。 */
    fun containsCjk(text: String): Boolean = CJK_REGEX.containsMatchIn(text)

    /**
     * 将自然语言查询转换为适合英文 CLIP 文本编码器的提示词。
     *
     * - 纯英文查询原样返回；
     * - 中文或中英混合查询按词典最长匹配拼接为英文短语，同时保留所有英文/数字片段；
     * - 若输入为未收录的生僻中文词，保留原文作为兜底，避免返回空串。
     */
    fun translate(query: String): TranslationResult {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            return TranslationResult(original = query, englishPrompt = "", matchedTerms = emptyList(), hasCjk = false)
        }
        val hasCjk = containsCjk(trimmed)
        if (!hasCjk) {
            return TranslationResult(
                original = trimmed,
                englishPrompt = trimmed,
                matchedTerms = emptyList(),
                hasCjk = false,
            )
        }

        val tokens = LinkedHashSet<String>()
        val matchedTerms = mutableListOf<String>()
        val asciiBuf = StringBuilder()

        fun flushAscii() {
            val part = asciiBuf.toString().trim()
            if (part.isNotEmpty()) {
                tokens += part
            }
            asciiBuf.clear()
        }

        var i = 0
        while (i < trimmed.length) {
            val ch = trimmed[i]
            if (ch.code < 128) {
                if (ch.isLetterOrDigit() || ch == '-' || ch == '_' || ch == '+' || ch == '.') {
                    asciiBuf.append(ch)
                } else {
                    flushAscii()
                }
                i++
                continue
            }
            flushAscii()

            // 最长词优先匹配
            var matchedKey: String? = null
            val maxLen = minOf(MAX_KEY_LEN, trimmed.length - i)
            for (len in maxLen downTo 1) {
                val candidate = trimmed.substring(i, i + len)
                if (PHRASE_MAP.containsKey(candidate)) {
                    matchedKey = candidate
                    break
                }
            }
            if (matchedKey != null) {
                val translated = PHRASE_MAP.getValue(matchedKey)
                matchedTerms += matchedKey
                translated.split(' ').forEach { word ->
                    if (word.isNotBlank()) tokens += word
                }
                i += matchedKey.length
            } else {
                // 跳过助词（的/在/和/与/里/中/上/下/一张/照片）或未收录单字
                i++
            }
        }
        flushAscii()

        val prompt = if (tokens.isEmpty()) {
            trimmed
        } else {
            tokens.joinToString(" ")
        }
        return TranslationResult(
            original = trimmed,
            englishPrompt = prompt,
            matchedTerms = matchedTerms,
            hasCjk = true,
        )
    }

    /** 便捷方法：直接返回送入 CLIP 文本编码器的最终提示词。 */
    fun toClipPrompt(query: String): String = translate(query).englishPrompt
}
