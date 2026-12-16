package com.example.data.remote

import com.example.data.model.IgProfile

data class UzbekFollowEvaluation(
    val isUzbekistan: Boolean,
    val passesFollowBackCheck: Boolean,
    val shouldFollow: Boolean,
    val uzbekReason: String,
    val followBackSummary: String,
    val skipReason: String?,
)

object UzbekistanProfileFilter {

    private val foreignFlags = listOf(
        "🇷🇺", "🇹🇷", "🇰🇿", "🇰🇬", "🇹🇯", "🇺🇸", "🇬🇧", "🇩🇪", "🇦🇪",
        "🇮🇳", "🇵🇰", "🇸🇦", "🇪🇬", "🇰🇷", "🇯🇵", "🇨🇳", "🇫🇷", "🇮🇹",
        "🇪🇸", "🇧🇷", "🇦🇿", "🇮🇩", "🇲🇾", "🇧🇩", "🇦🇫", "🇮🇷", "🇺🇦",
    )

    private val foreignCountryCodes = listOf(
        "+7 ", "+7(", "+90", "+1 ", "+44", "+49", "+33", "+34", "+39",
        "+91", "+92", "+996", "+992", "+993", "+994", "+971", "+82", "+81",
        "+86", "+380", "+62", "+60", "+880",
    )

    private val foreignLocations = listOf(
        "moscow", "moskva", "москва", "saint petersburg", "санкт-петербург",
        "almaty", "алматы", "astana", "астана", "shymkent", "шымкент",
        "bishkek", "бишкек", "dushanbe", "душанбе", "ashgabat",
        "istanbul", "ankara", "izmir", "antalya", "türkiye", "turkiye",
        "dubai", "abu dhabi", "london", "new york", "los angeles", "miami",
        "paris", "berlin", "munich", "tokyo", "seoul", "beijing", "shanghai",
        "delhi", "mumbai", "bangalore", "lahore", "karachi", "islamabad",
        "dhaka", "cairo", "riyadh", "tehran", "baku", "tbilisi", "yerevan",
        "kyiv", "kiev", "minsk", "warsaw", "jakarta", "kuala lumpur",
        "russia", "россия", "kazakhstan", "қазақстан", "казахстан",
        "kyrgyzstan", "tajikistan", "indonesia", "india", "pakistan", "brazil",
    )

    private val uzbekGeoAndDomainTokens = listOf(
        "toshkent", "tashkent", "тошкент", "ташкент",
        "samarqand", "samarkand", "самарканд", "самарқанд",
        "buxoro", "bukhara", "бухоро", "бухара",
        "andijon", "andijan", "андижон", "андижан",
        "namangan", "наманган",
        "fargona", "farg'ona", "fargʻona", "fergana", "фарғона", "фаргона",
        "xorazm", "khorezm", "хоразм",
        "urganch", "urgench", "урганч",
        "qarshi", "karshi", "қарши", "карши",
        "navoiy", "navoi", "навоий", "навои",
        "jizzax", "jizzakh", "жиззах", "джизак",
        "nukus", "нукус", "qoraqalpog", "karakalpak", "қорақалпоқ",
        "termiz", "termez", "термиз",
        "qoqon", "qo'qon", "qoʻqon", "kokand", "қўқон",
        "margilon", "marg'ilon", "margʻilon", "марғилон",
        "guliston", "sirdaryo", "surxondaryo", "qashqadaryo",
        "chirchiq", "olmaliq", "angren", "bekobod", "shahrisabz",
        "denov", "asaka", "chust", "xiva", "khiva", "rishton", "quva",
        "yangiyol", "keles", "ohangaron", "chortoq", "kosonsoy",
        "shaxrixon", "shahrixon", "gijduvon", "g'ijduvon", "zarafshon",
        "uzbekistan", "o'zbekiston", "oʻzbekiston", "ozbekiston",
        "ўзбекистон", "узбекистан", "uzbek", "o'zbek", "oʻzbek", "ozbek",
    )

    private val uzbekBioWords = listOf(
        // Everyday Uzbek Latin & Cyrillic words in bios
        "assalom", "assalomu", "alaykum", "salom", "xush kelibsiz",
        "murojaat", "hamkorlik", "yetkazib", "dastavka", "zakaz",
        "buyurtma", "chegirma", "do'kon", "doʻkon", "dokon", "savdo",
        "xizmat", "tadbirkor", "qabulxona", "viloyat", "tuman", "shahar",
        "qishloq", "mahalla", "manzil", "so'm", "soʻm", "kuningiz",
        "xayrli", "hayrli", "muborak", "juma", "ramazon", "hayit",
        "navroz", "navro'z", "vatan", "yurt", "oila", "ota", "ona",
        "onajon", "otajon", "do'st", "doʻst", "dost", "sevgi", "yurak",
        "baxt", "baxtli", "hayot", "xayot", "sabr", "shukur", "shukr",
        "olloh", "xudo", "inshaalloh", "inshoolloh", "alhamdulillah",
        "alhamdulilah", "subhanalloh", "duo", "namoz", "talaba",
        "o'quvchi", "oquvchi", "maktab", "universitet", "kollej", "litsey",
        "yoshlar", "futbol", "musiqa", "qo'shiq", "qoshiq", "rasm",
        "shaxsiy", "rasmiy", "reklama", "aloqa", "nomer", "raqam",
        "ishonch", "sifat", "arzon", "narx", "omad", "tabassum",
        "chiroyli", "go'zal", "gozal", "aziz", "qadrli", "mehribon",
        "obuna", "podpiska", "yigit", "qiz", "aka", "uka", "opa",
        "singil", "qiziq", "kulgu", "hazil", "yangilik", "tezkor",
        "mening", "sizning", "bizning", "uchun", "bilan", "faqat",
        "yangi", "yaxshi", "zo'r", "zor", "dunyo", "orzu", "maqsad",
        "harakat", "mehnat", "tinchlik", "sog'liq", "sogliq", "kitob",
        "ustoz", "shogird", "tashkent", "uzb",
        // Cyrillic Uzbek words
        "салом", "ассалому", "ҳаёт", "бахт", "сабр", "шукур", "оила",
        "дўст", "севги", "юрак", "шахсий", "расмий", "реклама", "мурожаат",
        "етказиб", "буюртма", "чегирма", "дўкон", "вилоят", "туман",
        "шаҳар", "манзил", "талаба", "мактаб", "омад", "ўзбек",
    )

    private val uzbekFirstAndLastNames = setOf(
        // Male & surname tokens
        "aziz", "azizbek", "azizjon", "jasur", "jasurbek", "sardor", "sardorbek",
        "behruz", "bexruz", "dilshod", "dilshodbek", "shoxrux", "shohrux", "shohruh",
        "ulugbek", "ulug", "bobur", "boburbek", "temur", "temurbek", "timur",
        "otabek", "farrux", "javohir", "javoxir", "islom", "islombek", "iskandar",
        "muhammad", "muhammadali", "abdulaziz", "abdulloh", "abdulla", "jahongir",
        "jaxongir", "baxtiyor", "bahtiyor", "rustam", "sanjar", "sanjarbek",
        "jamshid", "umid", "umidjon", "umidbek", "doston", "dostonbek", "nodir",
        "nodirbek", "laziz", "lazizbek", "bunyod", "bunyodbek", "oybek", "alisher",
        "komil", "komiljon", "shuhrat", "shuxrat", "akmal", "akmaljon", "davron",
        "anvar", "ravshan", "behzod", "bexzod", "bekzod", "begzod", "dilmurod",
        "elbek", "farhod", "farxod", "xurshid", "khurshid", "zafar", "husniddin",
        "fazliddin", "kamoliddin", "jaloliddin", "sirojiddin", "zayniddin",
        "badriddin", "muhiddin", "muxiddin", "shamsiddin", "nuriddin", "islomiddin",
        "nasriddin", "sadriddin", "sherzod", "mirjalol", "diyor", "diyorbek",
        "aslbek", "asliddin", "sarvar", "sarvarbek", "abror", "shohjahon", "shoxjaxon",
        "quvonchbek", "ozodbek", "shahzod", "shaxzod", "abbos", "humoyun", "ibrohim",
        "ismoil", "bilol", "zubayr", "umar", "usmon", "hasan", "husan", "xusan",
        "doniyor", "samandar", "firdavs", "suhrob", "bahodir", "baxodir", "sherali",
        "zohid", "zoxid", "sobir", "qobil", "komron", "imron", "amir", "shahboz",
        "shaxboz", "asror", "akbar", "xolmurod", "tohir", "toxir", "muzaffar",
        "odil", "oyatillo", "nurillo", "nurali", "xayot", "bahrom", "baxrom",
        "shavkat", "mirzo", "siroj", "rahmatullo", "olim", "halim", "salim",
        "karim", "nosir", "nosirjon", "qodir", "mansur", "maqsud", "mahmud",
        "maxmud", "ahmad", "axmad", "ikrom", "ilhom", "ilxom", "isfandiyor",
        "azamat", "rashid", "farid", "vohid", "muhsin", "muxsin", "yoqub",
        "yodgor", "yorqin", "zulfiqor", "murod", "murodjon", "shodmon", "ergash",
        "xudoyberdi", "xudoberdi", "sulton", "orif", "ortiq", "qudrat", "haydar",
        "xaydar", "turgun", "xolbek", "jurabek", "mirza", "shokir", "zokir",
        "botir", "qahramon", "tolib", "golib", "dilovar", "jamol", "kamol",
        "jalol", "ruslan", "arslon", "lochin", "mironshoh", "shahriyor", "shaxriyor",
        // Female tokens
        "zilola", "zilolaxon", "madina", "madinaxon", "malika", "malikaxon",
        "dilnoza", "sevara", "gulnoza", "shaxlo", "shahlo", "nigora", "munisa",
        "kamola", "feruza", "barno", "ozoda", "ozodaxon", "rayhon", "rayxona",
        "mohira", "umida", "nargiza", "shahnoza", "shaxnoza", "gulbahor",
        "parizoda", "durdona", "kumush", "sayyora", "nilufar", "gulnora",
        "muqaddas", "maftuna", "mahliyo", "shodiya", "nafisa", "gulchehra",
        "oygul", "hilola", "ruxshona", "ruhshona", "mohinur", "fotima", "zuhra",
        "zuxra", "xurshida", "shahzoda", "shaxzoda", "laylo", "dilbar", "dilfuza",
        "gulmira", "gulira", "guli", "gulshan", "gulchiroy", "gulzoda", "nodira",
        "mohinabonu", "bonu", "sevinch", "intizor", "farida", "farangiz", "farzona",
        "dilrabo", "dilafruz", "munojat", "munira", "nasiba", "karomat", "saodat",
        "sadoqat", "lobar", "mushtariy", "shirin", "sitora", "shoxista", "shohista",
        "mohichehra", "parvina", "zarina", "sabina", "robiya", "soliha", "yasmina",
        "osiyo", "hadicha", "xadiycha", "oysha", "maryam", "zaynab", "sumayya",
        "safiya", "ruqiya", "halima", "xalima", "muhabbat", "muxabbat", "latofat",
        "matluba", "marhabo", "mavluda", "mahfuza", "mahbuba", "dilobar", "guzal",
        "gozal", "charos", "nigina", "dinara", "dildora", "dilora", "komila",
        "jamila", "xolida", "hamida", "xamida", "shabnam", "gulhayo", "gulrux",
        "shahrizoda", "shaxrizoda", "dilorom", "iroda", "gulshoda", "shabbona",
        // Common surnames
        "karimov", "karimova", "rahimov", "rahimova", "raxmatov", "raxmatova",
        "ergashev", "ergasheva", "tursunov", "tursunova", "toshmatov", "toshmatova",
        "rasulov", "rasulova", "islomov", "islomova", "usmonov", "usmonova",
        "abdullayev", "abdullayeva", "abdullaev", "azimov", "azimova",
        "qodirov", "qodirova", "xolmatov", "nazarov", "nazarova",
        "yusupov", "yusupova", "alimov", "alimova", "sharipov", "sharipova",
        "murodov", "murodova", "sultonov", "sultonova", "saidov", "saidova",
        "umarov", "umarova", "mirzayev", "mirzayeva", "norboyev", "normatov",
        "xojaev", "xojayev", "qosimov", "qosimova", "tojiboyev", "bobojonov",
        "valiyev", "valiyeva", "hasanov", "hasanova", "xasanov", "xasanova",
        "husanov", "xusanov", "axmedov", "ahmedov", "akhmedov", "muminov",
        "mo'minov", "turayev", "to'rayev", "oripov", "oripova", "sobirov",
    )

    private val uzbekNameSuffixes = listOf(
        "bek", "jon", "xon", "mirzo", "shox", "shoh", "bonu", "niso",
    )

    fun hasQuickForeignMarker(username: String, fullName: String): Boolean {
        val combined = "$username $fullName"
        if (containsDisallowedScript(combined)) return true
        val hasUzFlag = combined.contains("🇺🇿")
        if (!hasUzFlag && foreignFlags.any { combined.contains(it) }) return true
        val lower = combined.lowercase()
        val hasUzGeo = uzbekGeoAndDomainTokens.any { lower.contains(it) }
        if (!hasUzGeo && !hasUzFlag && foreignLocations.any { containsWordOrToken(lower, it) }) {
            return true
        }
        return false
    }

    fun evaluate(profile: IgProfile): UzbekFollowEvaluation {
        val uzbekMatch = detectUzbekistanOrigin(profile)
        if (!uzbekMatch.first) {
            return UzbekFollowEvaluation(
                isUzbekistan = false,
                passesFollowBackCheck = false,
                shouldFollow = false,
                uzbekReason = "",
                followBackSummary = "",
                skipReason = uzbekMatch.second,
            )
        }

        val followBack = evaluateFollowBack(profile)
        return UzbekFollowEvaluation(
            isUzbekistan = true,
            passesFollowBackCheck = followBack.first,
            shouldFollow = followBack.first,
            uzbekReason = uzbekMatch.second,
            followBackSummary = followBack.third,
            skipReason = if (followBack.first) null else followBack.second,
        )
    }

    private fun detectUzbekistanOrigin(profile: IgProfile): Pair<Boolean, String> {
        val rawAll = listOf(
            profile.username,
            profile.fullName,
            profile.biography,
            profile.externalUrl,
        ).joinToString(" ")
        val lowerAll = rawAll.lowercase()
        val lowerUsername = profile.username.lowercase()

        val hasUzFlag = rawAll.contains("🇺🇿")
        val hasPlus998 = rawAll.contains("+998") || Regex("""\b998\d{9}\b""").containsMatchIn(rawAll)
        val hasUzDomain = lowerAll.contains(".uz") ||
            Regex("""(?:^|[._-])uzb?(?:$|[._\-\d])""").containsMatchIn(lowerUsername) ||
            Regex("""\buzb?\b""").containsMatchIn(lowerAll)

        // Check foreign disqualifiers first unless strong Uzbek indicators override
        if (containsDisallowedScript(rawAll)) {
            return false to "Chet el yozuvi (O'zbekiston emas) — o'tkazildi"
        }

        val hasKazakhOrKyrgyzSpecificLetters = rawAll.any {
            it in charArrayOf('ә', 'Ә', 'ө', 'Ө', 'ү', 'Ү', 'ұ', 'Ұ', 'і', 'І', 'ң', 'Ң', 'ғ', 'Ғ')
        } && rawAll.none { it in charArrayOf('ў', 'Ў', 'ҳ', 'Ҳ') } && !hasUzFlag && !hasPlus998 && !hasUzDomain

        if (hasKazakhOrKyrgyzSpecificLetters) {
            return false to "Chet el (Qo'shni davlat) profili — o'tkazildi"
        }

        if (!hasUzFlag && foreignFlags.any { rawAll.contains(it) }) {
            return false to "Chet el bayrog'i — o'tkazildi"
        }

        if (!hasPlus998 && !hasUzFlag && foreignCountryCodes.any { rawAll.contains(it) }) {
            return false to "Chet el telefon kodi — o'tkazildi"
        }

        val matchedUzGeo = uzbekGeoAndDomainTokens.firstOrNull { lowerAll.contains(it) }
        if (!hasUzFlag && !hasPlus998 && matchedUzGeo == null && !hasUzDomain) {
            val foreignLoc = foreignLocations.firstOrNull { containsWordOrToken(lowerAll, it) }
            if (foreignLoc != null) {
                return false to "Chet el joylashuvi ($foreignLoc) — o'tkazildi"
            }
        }

        // Positive Uzbekistan proof signals (profile nick + inner text)
        if (hasUzFlag) return true to "🇺🇿 bayroq"
        if (hasPlus998) return true to "+998 raqami"
        if (hasUzDomain) return true to ".uz / uz belgisi"
        if (matchedUzGeo != null) return true to matchedUzGeo.replaceFirstChar { it.uppercaseChar() }

        if (rawAll.any { it in charArrayOf('ў', 'Ў', 'қ', 'Қ', 'ғ', 'Ғ', 'ҳ', 'Ҳ') }) {
            return true to "O'zbek kirill yozuvi"
        }

        if (Regex("""(?i)\b\w*(o'|g'|oʻ|gʻ|o’|g’)\w*""").containsMatchIn(rawAll)) {
            return true to "O'zbekcha matn"
        }

        val matchedBioWord = uzbekBioWords.firstOrNull { containsWordOrToken(lowerAll, it) }
        if (matchedBioWord != null) {
            return true to "O'zbekcha yozuv"
        }

        val nickAndBioTokens = Regex("""[a-zA-Z'ʻ’]+""")
            .findAll(lowerAll)
            .map { it.value.replace("'", "").replace("ʻ", "").replace("’", "") }
            .toList()

        val matchedName = nickAndBioTokens.firstOrNull { it in uzbekFirstAndLastNames }
        if (matchedName != null) {
            return true to "O'zbek ismi"
        }

        val nickTokens = Regex("""[a-zA-Z]+""")
            .findAll("${profile.username} ${profile.fullName}".lowercase())
            .map { it.value }
            .toList()

        val matchedSuffix = nickTokens.firstOrNull { token ->
            token.length >= 5 && uzbekNameSuffixes.any { suffix -> token.endsWith(suffix) }
        }
        if (matchedSuffix != null) {
            return true to "O'zbekcha nik"
        }

        return false to "O'zbekiston belgisi topilmadi — o'tkazildi"
    }

    /**
     * Evaluates follower/following numbers to determine whether this profile is likely to follow back.
     * Returns Triple(accepted, rejectReason, summaryLabel).
     */
    private fun evaluateFollowBack(profile: IgProfile): Triple<Boolean, String, String> {
        val followers = profile.followersCount
        val following = profile.followingCount

        // If counts weren't returned by fallback endpoint, do not reject solely on missing counters
        if (followers == 0 && following == 0) {
            return Triple(true, "", "O'zbek profili")
        }

        if (profile.isVerified && followers > 50_000) {
            return Triple(
                false,
                "Tasdiqlangan mashhur profil ($followers obunachi) — qaytarish ehtimoli past",
                "",
            )
        }

        if (following >= 7_450) {
            return Triple(
                false,
                "Profilning obuna limiti to'lgan ($following/7500) — qayta obuna bo'la olmaydi",
                "",
            )
        }

        if (following < 5) {
            return Triple(
                false,
                "Kam odamga obuna bo'lgan ($following ta) — obuna qaytarmasligi mumkin",
                "",
            )
        }

        if (followers > 35_000 && following < 500) {
            return Triple(
                false,
                "Katta profil ($followers obunachi / $following obuna) — qaytarish past",
                "",
            )
        }

        val ratio = following.toFloat() / followers.coerceAtLeast(1).toFloat()
        if (followers > 250 && ratio < 0.15f && following < 1_000) {
            return Triple(
                false,
                "Obuna qaytarish nisbati past ($followers obunachi / $following obuna)",
                "",
            )
        }

        val estimatedPercent = (ratio * 100f).toInt().coerceIn(20, 99)
        val summary = "$followers obunachi • $following obuna (~$estimatedPercent% qaytarish)"
        return Triple(true, "", summary)
    }

    private fun containsDisallowedScript(text: String): Boolean {
        for (ch in text) {
            val code = ch.code
            val isArabic = code in 0x0600..0x06FF
            val isDevanagari = code in 0x0900..0x097F
            val isBengali = code in 0x0980..0x09FF
            val isThai = code in 0x0E00..0x0E7F
            val isGeorgian = code in 0x10A0..0x10FF
            val isHangul = code in 0xAC00..0xD7AF
            val isKana = code in 0x3040..0x30FF
            val isCjk = code in 0x4E00..0x9FFF
            if (isArabic || isDevanagari || isBengali || isThai || isGeorgian || isHangul || isKana || isCjk) {
                return true
            }
        }
        return false
    }

    private fun containsWordOrToken(haystack: String, needle: String): Boolean {
        if (!haystack.contains(needle)) return false
        return Regex("""(?:^|[^a-zа-яёўқғҳ'])${Regex.escape(needle)}(?:$|[^a-zа-яёўқғҳ'])""").containsMatchIn(haystack)
    }
}
