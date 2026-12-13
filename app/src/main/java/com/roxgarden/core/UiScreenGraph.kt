package com.roxgarden.core

import android.graphics.Bitmap
import java.util.ArrayDeque

/**
 * Identitas setiap layar / modal / panel dalam game Ragnarok X.
 * Seluruh node dikalibrasi langsung dari emulator (1280×720 kanonik).
 */
enum class ScreenId {
    HUD_MAIN,
    LEAVE_DIALOG,
    CHARACTER_DEAD,
    ODIN_STAMINA_FULL_DIALOG,
    REWARD_RETRIEVAL,
    GAME_POPUP,
    AUTO_ATTACK_POPUP,
    GARDENING_ENCYCLOPEDIA,
    MISSION_BOARD,
    GUILD_ORDER,
    GUILD_ORDER_SUBMIT_ITEM,
    WORLD_MAP,
    ODIN_BLESSING,
    ODIN_TRAINING_POINTS,
    CHARACTER_PROFILE,
    LIFE_SKILLS,
    CARNIVAL,
    REGION_MAP,
    BACKPACK,
    GUILD,
    MOUNT,
    SKILLS,
    WARDROBE,
    COMPANION,
    PET,
    SHADOW_EQUIPMENT,
    TOME_OF_NOVICE,
    AWAKENING,
    DIVINITY,
    SETTINGS,
    EXCHANGE_CENTER,
    SEASON,
    ACADEMY_HANDBOOK,
    MVP_BOARD,
    KINGDOM_PASS,
    REWARDS,
    BATTLE_ACHIEVEMENT,
    RETURN_CHALLENGE,
    KAFRA_PLUS,
    AMAZING_EVENTS,
    PACK_COLLECTION,
    FROSTBOUND_EVENT,
    FRIENDS_PANEL,
    MAIL_PANEL,
    CAMERA_MODE,
    CHAT_PANEL,
    UNKNOWN
}

/** Aksi transisi antar layar pada graf UI. */
sealed class UiAction {
    object PressBack : UiAction() {
        override fun toString(): String = "PressBack"
    }

    data class TapFrac(val fx: Float, val fy: Float, val label: String) : UiAction() {
        override fun toString(): String = "TapFrac($label @ ${"%.3f".format(fx)},${"%.3f".format(fy)})"
    }

    data class TapWord(val word: String) : UiAction() {
        override fun toString(): String = "TapWord('$word')"
    }
}

data class UiEdge(val to: ScreenId, val action: UiAction)

/**
 * Node layar pada graf UI.
 *
 * @property priority Urutan evaluasi (lebih tinggi menang lebih dulu). Dialog sistem & sub-panel
 *                    harus di atas panel induk & HUD_MAIN agar tidak salah terbaca.
 * @property markers Daftar frasa multi-kata unik di dalam panel (di luar pita chat).
 *                   JANGAN gunakan label ikon HUD tunggal karena muncul di HUD_MAIN.
 * @property allWordCombos Daftar kombinasi kata yang semuanya harus ada (untuk panel minim teks).
 * @property isRecoverablePanel True jika ini panel/modal yang harus dianggap PANEL_STUCK oleh
 *                              GardenService dan ditutup otomatis menuju HUD_MAIN.
 * @property closeEdges Edge keluar terverifikasi (urutan: aksi utama di index 0, fallback di index 1).
 * @property openEdges Edge masuk terverifikasi dari layar ini (dokumentasi & navigasi maju).
 */
data class ScreenNode(
    val id: ScreenId,
    val priority: Int,
    val markers: List<String>,
    val allWordCombos: List<List<String>> = emptyList(),
    val isRecoverablePanel: Boolean,
    val closeEdges: List<UiEdge>,
    val openEdges: List<UiEdge> = emptyList()
)

/**
 * Graf layar terpusat untuk mengidentifikasi posisi bot saat tersesat dan mencari jalur keluar
 * terpendek (BFS) kembali ke [ScreenId.HUD_MAIN].
 */
object UiScreenGraph {
    /**
     * Pita chat ada di dasar layar (y > 0.78) dan berisi teks bebas dari pemain lain.
     * Semua pencocokan penanda wajib mengecualikan pita ini supaya pesan chat tidak memicu Back.
     */
    const val CHAT_TOP_FRAC = 0.78f

    // Koordinat kanonik tombol toggle (+/- / panah) toolbar kanan atas di HUD_MAIN.
    // Saat toolbar 5 baris ini terbuka, deretan ikonnya menutupi tombol/orb Gardening.
    const val TOP_TOOLBAR_TOGGLE_FX = 0.815f
    const val TOP_TOOLBAR_TOGGLE_FY = 0.064f

    // Area overlay Valkyrie saat karakter mati berada di pojok kanan bawah (x >= 0.68, y >= 0.74),
    // terpisah dari kotak chat pemain yang berada di tengah bawah (x: 0.30..0.68, y > 0.78).
    const val RESURRECT_MIN_X = 0.68f
    const val RESURRECT_MIN_Y = 0.74f
    const val RESURRECT_BTN_FX = 0.836f
    const val RESURRECT_BTN_FY = 0.883f

    private val DEATH_OVERLAY_MARKERS = listOf(
        "heralding your death",
        "resurrect"
    )

    // Papan misi yang SEMUA tugasnya selesai hanya dikenali dari "All of today's quests have been
    // completed." di pojok kiri bawah (terukur x=0.209 y=0.924), yaitu di dalam pita chat; judul
    // "Bounty Quest" sebagian tertutup bubble melayang. Tanpa pengecualian ini papannya terbaca
    // HUD_MAIN karena kata "quest", lalu tertinggal terbuka. Batas x aman: kotak chat mulai 0.355.
    private const val BOARD_DONE_MAX_X = 0.33f
    private const val BOARD_DONE_MIN_Y = 0.85f

    private fun isBoardDoneText(lower: String): Boolean =
        "questshavebeencompleted" in lower.filter { it.isLetter() }

    fun isDeathOverlayText(lower: String): Boolean =
        DEATH_OVERLAY_MARKERS.any { it in lower }

    /**
     * True jika kotak teks OCR di (cxFrac, cyFrac) boleh ikut identifikasi layar:
     * semua teks di atas pita chat (`cy <= 0.78`), ATAU khusus penanda overlay kematian
     * di pojok kanan bawah (`x >= 0.68, y >= 0.74`) agar tombol "Resurrect" tetap terbaca
     * tanpa membocorkan teks chat tengah ataupun ikon HUD bawah ("Settings", dll.), ATAU
     * kalimat "misi hari ini selesai" milik papan misi di pojok kiri bawah.
     */
    fun shouldIncludeOcrBox(cxFrac: Float, cyFrac: Float, textLower: String): Boolean =
        cyFrac <= CHAT_TOP_FRAC ||
            (cxFrac >= RESURRECT_MIN_X && cyFrac >= RESURRECT_MIN_Y && isDeathOverlayText(textLower)) ||
            (cxFrac <= BOARD_DONE_MAX_X && cyFrac >= BOARD_DONE_MIN_Y && isBoardDoneText(textLower))

    private val TOP_TOOLBAR_LABELS = listOf(
        "pack collection",
        "reward retrieval",
        "return challenge",
        "frostbound",
        "shopping carnival",
        "snowy saving",
        "exchange center",
        "kafra plus",
        "kingdom pass",
        "amazing events",
        "academy handbook"
    )

    fun isTopToolbarLabelsPresent(lower: String): Boolean =
        TOP_TOOLBAR_LABELS.any { it in lower }

    /**
     * True hanya jika bot sedang berada di [ScreenId.HUD_MAIN] DAN label ikon toolbar kanan atas
     * terbaca pada area non-chat. Mensyaratkan `HUD_MAIN` agar modal penuh seperti `PACK_COLLECTION`
     * atau `REWARD_RETRIEVAL` tidak salah dikira sebagai toolbar HUD yang terbuka.
     */
    fun isTopToolbarExpandedOnHud(fullNonChatLower: String): Boolean =
        identify(fullNonChatLower).screen == ScreenId.HUD_MAIN &&
            isTopToolbarLabelsPresent(fullNonChatLower)

    data class Identification(val screen: ScreenId, val matchedMarker: String?)

    val nodes: List<ScreenNode> = listOf(
        // ── Prioritas tertinggi: dialog sistem & popup khusus ──
        ScreenNode(
            id = ScreenId.LEAVE_DIALOG,
            priority = 100,
            markers = listOf("leave the game", "leave game"),
            isRecoverablePanel = false,
            closeEdges = listOf(
                UiEdge(ScreenId.HUD_MAIN, UiAction.TapWord("cancel")),
                UiEdge(ScreenId.HUD_MAIN, UiAction.TapFrac(0.425f, 0.639f, "Leave:cancel"))
            )
        ),
        // Overlay Valkyrie saat karakter mati (HP 0) menutupi menu kanan bawah sehingga navigasi macet.
        ScreenNode(
            id = ScreenId.CHARACTER_DEAD,
            priority = 99,
            markers = listOf("heralding your death", "resurrect"),
            isRecoverablePanel = true,
            closeEdges = listOf(
                UiEdge(ScreenId.HUD_MAIN, UiAction.TapFrac(RESURRECT_BTN_FX, RESURRECT_BTN_FY, "Death:resurrect"))
            )
        ),
        // Popup konfirmasi saat stamina penuh (4000/4000) dan tombol Odin OFF ditekan.
        // Tap Cancel agar Odin tetap hemat (tidak terbakar percuma saat stamina penuh).
        ScreenNode(
            id = ScreenId.ODIN_STAMINA_FULL_DIALOG,
            priority = 98,
            markers = listOf("your stamina is full", "reactivate odin"),
            isRecoverablePanel = true,
            closeEdges = listOf(
                UiEdge(ScreenId.ODIN_BLESSING, UiAction.TapFrac(0.418f, 0.642f, "OdinStaminaFull:cancel")),
                UiEdge(ScreenId.ODIN_BLESSING, UiAction.TapFrac(0.686f, 0.413f, "OdinStaminaFull:x"))
            )
        ),
        // Harus di atas GAME_POPUP karena modal Reward Retrieval memuat tombol "Retrieve Now".
        ScreenNode(
            id = ScreenId.REWARD_RETRIEVAL,
            priority = 95,
            markers = listOf(
                "free retrieval chances",
                "awaiting retrieval",
                "current retrieval ratio",
                "kafra's vip card"
            ),
            isRecoverablePanel = true,
            closeEdges = listOf(
                UiEdge(ScreenId.HUD_MAIN, UiAction.PressBack),
                UiEdge(ScreenId.HUD_MAIN, UiAction.TapFrac(0.708f, 0.165f, "RewardRetrieval:x"))
            )
        ),
        ScreenNode(
            id = ScreenId.GAME_POPUP,
            priority = 90,
            markers = listOf(
                "welcome back",
                "midgard",
                "unclaimed reward",
                "retrieve now",
                "retrieve them",
                "do not remind",
                "absen lama",
                "reclaim",
                "jangan tampilkan"
            ),
            isRecoverablePanel = false,
            closeEdges = listOf(
                UiEdge(ScreenId.HUD_MAIN, UiAction.TapFrac(0.738f, 0.396f, "GamePopup:x"))
            )
        ),
        ScreenNode(
            id = ScreenId.AUTO_ATTACK_POPUP,
            priority = 85,
            markers = listOf("auto attack nearby monsters", "auto attack nearby"),
            isRecoverablePanel = true,
            closeEdges = listOf(
                UiEdge(ScreenId.HUD_MAIN, UiAction.PressBack),
                UiEdge(ScreenId.HUD_MAIN, UiAction.TapFrac(0.640f, 0.760f, "AutoPopup:toggle"))
            )
        ),

        // ── Sub-panel 2-level (wajib di atas HUD_MAIN & panel induk jika berbagi kata) ──
        // Terverifikasi live: 1x BACK di Gardening Encyclopedia langsung balik ke HUD_MAIN;
        // panah pink bersayap di pojok kanan atas balik ke Life Skills.
        ScreenNode(
            id = ScreenId.GARDENING_ENCYCLOPEDIA,
            priority = 70,
            markers = listOf(
                "gardening encyclopedia",
                "gardening level",
                "gardening exp",
                "common area",
                "growth time",
                "currently gatherable"
            ),
            isRecoverablePanel = true,
            closeEdges = listOf(
                UiEdge(ScreenId.HUD_MAIN, UiAction.PressBack),
                UiEdge(ScreenId.LIFE_SKILLS, UiAction.TapFrac(0.934f, 0.128f, "GardenEncyc:arrow"))
            )
        ),
        ScreenNode(
            id = ScreenId.MISSION_BOARD,
            priority = 70,
            markers = listOf(
                "mission progress",
                "quests refresh",
                "complete immediately",
                "bounty quest",
                "quests have been completed",
                "questshavebeencompleted"   // OCR kadang menghilangkan spasi
            ),
            isRecoverablePanel = true,
            closeEdges = listOf(
                UiEdge(ScreenId.HUD_MAIN, UiAction.PressBack),
                UiEdge(ScreenId.HUD_MAIN, UiAction.TapFrac(0.910f, 0.080f, "MissionBoard:x"))
            )
        ),
        // Sub-modal Guild Order ("Submit Item") — harus di atas GUILD_ORDER karena tampil di atasnya.
        ScreenNode(
            id = ScreenId.GUILD_ORDER_SUBMIT_ITEM,
            priority = 86,
            markers = listOf("purchase now", "no item that meets"),
            allWordCombos = listOf(
                listOf("submit item", "submit"),
                listOf("submit item", "view source")
            ),
            isRecoverablePanel = true,
            closeEdges = listOf(
                UiEdge(ScreenId.GUILD_ORDER, UiAction.TapFrac(0.962f, 0.085f, "GuildOrderSubmit:x")),
                UiEdge(ScreenId.HUD_MAIN, UiAction.PressBack)
            )
        ),
        // Panel utama Guild Order (dibuka langsung lewat Carnival -> Guild Orders -> Go Now).
        ScreenNode(
            id = ScreenId.GUILD_ORDER,
            priority = 84,
            markers = listOf(
                "guild pass exp",
                "guild funds obtained",
                "order resets in",
                "advanced guild orders"
            ),
            allWordCombos = listOf(
                listOf("guild order", "contribution"),
                listOf("guild order", "owned")
            ),
            isRecoverablePanel = true,
            closeEdges = listOf(
                UiEdge(ScreenId.HUD_MAIN, UiAction.PressBack),
                UiEdge(ScreenId.HUD_MAIN, UiAction.TapFrac(0.914f, 0.078f, "GuildOrder:x"))
            )
        ),
        // Terverifikasi live: 2-level stack: World Map -> BACK -> Region Map -> BACK -> HUD_MAIN.
        ScreenNode(
            id = ScreenId.WORLD_MAP,
            priority = 70,
            markers = listOf(
                "affiliated areas",
                "defending guild",
                "show affiliated",
                "hide defending"
            ),
            isRecoverablePanel = true,
            closeEdges = listOf(
                UiEdge(ScreenId.REGION_MAP, UiAction.PressBack),
                UiEdge(ScreenId.REGION_MAP, UiAction.TapFrac(0.958f, 0.068f, "WorldMap:x"))
            )
        ),

        // ── Panel utama yang butuh prioritas lebih tinggi dari sub-panel/saudaranya ──
        // Harus di atas ODIN_TRAINING_POINTS karena layar induk Odin juga memuat tombol "Recommended Training Points".
        ScreenNode(
            id = ScreenId.ODIN_BLESSING,
            priority = 55,
            markers = listOf(
                "obtain blessing",
                "killing monsters automatically consumes",
                "turns off when stamina is full",
                "obtain 1:1 stamina"
            ),
            isRecoverablePanel = true,
            closeEdges = listOf(
                UiEdge(ScreenId.HUD_MAIN, UiAction.PressBack),
                UiEdge(ScreenId.HUD_MAIN, UiAction.TapFrac(0.793f, 0.125f, "Odin:x"))
            ),
            openEdges = listOf(
                UiEdge(
                    ScreenId.ODIN_TRAINING_POINTS,
                    UiAction.TapFrac(0.652f, 0.868f, "Odin:trainingPoints")
                )
            )
        ),
        // Terverifikasi live: 2-level stack: Training Points -> BACK -> Odin's Blessing -> BACK -> HUD_MAIN.
        ScreenNode(
            id = ScreenId.ODIN_TRAINING_POINTS,
            priority = 50,
            markers = listOf("recommended training points"),
            isRecoverablePanel = true,
            closeEdges = listOf(
                UiEdge(ScreenId.ODIN_BLESSING, UiAction.PressBack),
                UiEdge(ScreenId.ODIN_BLESSING, UiAction.TapFrac(0.898f, 0.095f, "OdinTP:x"))
            )
        ),
        // Harus di atas WARDROBE karena keduanya punya teks "Search by Item Name".
        ScreenNode(
            id = ScreenId.BACKPACK,
            priority = 55,
            markers = listOf("quick organize", "quick use", "main-hand", "off-hand"),
            isRecoverablePanel = true,
            closeEdges = listOf(
                UiEdge(ScreenId.HUD_MAIN, UiAction.PressBack),
                UiEdge(ScreenId.HUD_MAIN, UiAction.TapFrac(0.964f, 0.068f, "Backpack:x"))
            )
        ),
        ScreenNode(
            id = ScreenId.WARDROBE,
            priority = 50,
            markers = listOf("search by item name"),
            isRecoverablePanel = true,
            closeEdges = listOf(
                UiEdge(ScreenId.HUD_MAIN, UiAction.PressBack),
                UiEdge(ScreenId.HUD_MAIN, UiAction.TapFrac(0.958f, 0.056f, "Wardrobe:x"))
            )
        ),

        // ── Panel utama & menu atas/kanan lainnya ──
        ScreenNode(
            id = ScreenId.LIFE_SKILLS,
            priority = 50,
            markers = listOf("life skills in games", "upgrade function", "ro life"),
            isRecoverablePanel = true,
            closeEdges = listOf(
                UiEdge(ScreenId.HUD_MAIN, UiAction.PressBack),
                UiEdge(ScreenId.HUD_MAIN, UiAction.TapFrac(0.934f, 0.164f, "Life:x"))
            ),
            openEdges = listOf(
                UiEdge(
                    ScreenId.GARDENING_ENCYCLOPEDIA,
                    UiAction.TapFrac(0.379f, 0.722f, "Life:gardeningTile")
                )
            )
        ),
        ScreenNode(
            id = ScreenId.CARNIVAL,
            priority = 50,
            markers = listOf(
                "trial illusion",
                "endless tower",
                "tavern minigame",
                "coc mission",
                "daily instance",
                "otherworld gate",
                "mission board",
                "guild orders"
            ),
            isRecoverablePanel = true,
            closeEdges = listOf(
                UiEdge(ScreenId.HUD_MAIN, UiAction.PressBack),
                UiEdge(ScreenId.HUD_MAIN, UiAction.TapFrac(0.945f, 0.088f, "Carnival:x"))
            ),
            openEdges = listOf(
                UiEdge(ScreenId.MISSION_BOARD, UiAction.TapFrac(0.496f, 0.861f, "Carnival:missionBoard"))
            )
        ),
        ScreenNode(
            id = ScreenId.REGION_MAP,
            priority = 50,
            markers = listOf(
                "map info",
                "monsters on current map",
                "quests on current map",
                "lifeskill area",
                "other nearby players",
                "npcs on current map"
            ),
            isRecoverablePanel = true,
            closeEdges = listOf(
                UiEdge(ScreenId.HUD_MAIN, UiAction.PressBack),
                UiEdge(ScreenId.HUD_MAIN, UiAction.TapFrac(0.971f, 0.118f, "RegionMap:x"))
            ),
            openEdges = listOf(
                UiEdge(ScreenId.WORLD_MAP, UiAction.TapFrac(0.934f, 0.799f, "RegionMap:worldMap"))
            )
        ),
        ScreenNode(
            id = ScreenId.CHARACTER_PROFILE,
            priority = 50,
            markers = listOf("base stats", "other info", "stat points"),
            isRecoverablePanel = true,
            closeEdges = listOf(
                UiEdge(ScreenId.HUD_MAIN, UiAction.PressBack),
                UiEdge(ScreenId.HUD_MAIN, UiAction.TapFrac(0.880f, 0.114f, "Profile:x"))
            )
        ),
        ScreenNode(
            id = ScreenId.GUILD,
            priority = 50,
            markers = listOf(
                "guild information",
                "guild technology",
                "contact guild leader",
                "create guild",
                "request to join"
            ),
            isRecoverablePanel = true,
            closeEdges = listOf(
                UiEdge(ScreenId.HUD_MAIN, UiAction.PressBack),
                UiEdge(ScreenId.HUD_MAIN, UiAction.TapFrac(0.910f, 0.080f, "Guild:x"))
            )
        ),
        ScreenNode(
            id = ScreenId.MOUNT,
            priority = 50,
            markers = listOf(
                "mounted combat",
                "mount colorist",
                "cavalry class",
                "unlock condition"
            ),
            isRecoverablePanel = true,
            closeEdges = listOf(
                UiEdge(ScreenId.HUD_MAIN, UiAction.PressBack),
                UiEdge(ScreenId.HUD_MAIN, UiAction.TapFrac(0.910f, 0.080f, "Mount:x"))
            )
        ),
        ScreenNode(
            id = ScreenId.SKILLS,
            priority = 50,
            markers = listOf(
                "class skills",
                "remaining skill points",
                "level up effect",
                "fixed cooldown"
            ),
            isRecoverablePanel = true,
            closeEdges = listOf(
                UiEdge(ScreenId.HUD_MAIN, UiAction.PressBack),
                UiEdge(ScreenId.HUD_MAIN, UiAction.TapFrac(0.918f, 0.068f, "Skills:x"))
            )
        ),
        ScreenNode(
            id = ScreenId.COMPANION,
            priority = 50,
            markers = listOf(
                "star upgrade",
                "armor leecher",
                "clears all debuffs",
                "water/wind enhancement"
            ),
            isRecoverablePanel = true,
            closeEdges = listOf(
                UiEdge(ScreenId.HUD_MAIN, UiAction.PressBack),
                UiEdge(ScreenId.HUD_MAIN, UiAction.TapFrac(0.918f, 0.068f, "Companion:x"))
            )
        ),
        ScreenNode(
            id = ScreenId.PET,
            priority = 50,
            markers = listOf(
                "full energy",
                "deploy settings",
                "final physical def",
                "final aspd"
            ),
            isRecoverablePanel = true,
            closeEdges = listOf(
                UiEdge(ScreenId.HUD_MAIN, UiAction.PressBack),
                UiEdge(ScreenId.HUD_MAIN, UiAction.TapFrac(0.918f, 0.068f, "Pet:x"))
            )
        ),
        ScreenNode(
            id = ScreenId.SHADOW_EQUIPMENT,
            priority = 50,
            markers = listOf(
                "shadow equipment only",
                "equipment requirement",
                "awakening quest"
            ),
            isRecoverablePanel = true,
            closeEdges = listOf(
                UiEdge(ScreenId.HUD_MAIN, UiAction.PressBack),
                UiEdge(ScreenId.HUD_MAIN, UiAction.TapFrac(0.938f, 0.075f, "ShadowEquip:x"))
            )
        ),
        ScreenNode(
            id = ScreenId.TOME_OF_NOVICE,
            priority = 50,
            markers = emptyList(),
            allWordCombos = listOf(
                listOf("featured", "basics", "discussions"),
                listOf("guides", "discussions")
            ),
            isRecoverablePanel = true,
            closeEdges = listOf(
                UiEdge(ScreenId.HUD_MAIN, UiAction.PressBack),
                UiEdge(ScreenId.HUD_MAIN, UiAction.TapFrac(0.910f, 0.940f, "Tome:return"))
            )
        ),
        ScreenNode(
            id = ScreenId.AWAKENING,
            priority = 50,
            markers = listOf(
                "weapon awakening",
                "upgrade awakening",
                "refine awakening",
                "enchant awakening"
            ),
            isRecoverablePanel = true,
            closeEdges = listOf(
                UiEdge(ScreenId.HUD_MAIN, UiAction.PressBack)
            )
        ),
        ScreenNode(
            id = ScreenId.DIVINITY,
            priority = 50,
            markers = listOf(
                "divinity set effects",
                "divinity attributes",
                "tap the slot to equip"
            ),
            isRecoverablePanel = true,
            closeEdges = listOf(
                UiEdge(ScreenId.HUD_MAIN, UiAction.PressBack),
                UiEdge(ScreenId.HUD_MAIN, UiAction.TapFrac(0.915f, 0.068f, "Divinity:x"))
            )
        ),
        ScreenNode(
            id = ScreenId.SETTINGS,
            priority = 50,
            markers = listOf(
                "volume and sound effect",
                "background music",
                "voice chat volume",
                "return to character",
                "return to login"
            ),
            isRecoverablePanel = true,
            closeEdges = listOf(
                UiEdge(ScreenId.HUD_MAIN, UiAction.PressBack),
                UiEdge(ScreenId.HUD_MAIN, UiAction.TapFrac(0.916f, 0.075f, "Settings:x"))
            )
        ),
        ScreenNode(
            id = ScreenId.EXCHANGE_CENTER,
            priority = 50,
            markers = listOf(
                "i want to purchase",
                "i want to sell",
                "remaining low tax quota",
                "bid storage"
            ),
            isRecoverablePanel = true,
            closeEdges = listOf(
                UiEdge(ScreenId.HUD_MAIN, UiAction.PressBack),
                UiEdge(ScreenId.HUD_MAIN, UiAction.TapFrac(0.918f, 0.068f, "Exchange:x"))
            )
        ),
        ScreenNode(
            id = ScreenId.SEASON,
            priority = 50,
            markers = listOf(
                "tier display",
                "event calendar",
                "instance odyssey",
                "apex arena"
            ),
            isRecoverablePanel = true,
            closeEdges = listOf(
                UiEdge(ScreenId.HUD_MAIN, UiAction.PressBack),
                UiEdge(ScreenId.HUD_MAIN, UiAction.TapFrac(0.910f, 0.068f, "Season:x"))
            )
        ),
        ScreenNode(
            id = ScreenId.ACADEMY_HANDBOOK,
            priority = 50,
            markers = listOf(
                "adventurer's journey",
                "adventure level",
                "only view unlocked",
                "chasing your dreams"
            ),
            isRecoverablePanel = true,
            closeEdges = listOf(
                UiEdge(ScreenId.HUD_MAIN, UiAction.PressBack),
                UiEdge(ScreenId.HUD_MAIN, UiAction.TapFrac(0.905f, 0.088f, "Handbook:x"))
            )
        ),
        ScreenNode(
            id = ScreenId.MVP_BOARD,
            priority = 50,
            markers = listOf(
                "view attempts",
                "spawn location",
                "previous kill",
                "item drop"
            ),
            isRecoverablePanel = true,
            closeEdges = listOf(
                UiEdge(ScreenId.HUD_MAIN, UiAction.PressBack),
                UiEdge(ScreenId.HUD_MAIN, UiAction.TapFrac(0.914f, 0.078f, "MVP:x"))
            )
        ),
        ScreenNode(
            id = ScreenId.KINGDOM_PASS,
            priority = 50,
            markers = listOf(
                "glory pass",
                "purchase glory pass",
                "purchase level"
            ),
            isRecoverablePanel = true,
            closeEdges = listOf(
                UiEdge(ScreenId.HUD_MAIN, UiAction.PressBack),
                UiEdge(ScreenId.HUD_MAIN, UiAction.TapFrac(0.918f, 0.068f, "KingdomPass:x"))
            )
        ),
        ScreenNode(
            id = ScreenId.REWARDS,
            priority = 50,
            markers = listOf(
                "gift of the kings",
                "academic progress",
                "daily sign-in bonus"
            ),
            isRecoverablePanel = true,
            closeEdges = listOf(
                UiEdge(ScreenId.HUD_MAIN, UiAction.PressBack),
                UiEdge(ScreenId.HUD_MAIN, UiAction.TapFrac(0.918f, 0.068f, "Rewards:x"))
            )
        ),
        ScreenNode(
            id = ScreenId.BATTLE_ACHIEVEMENT,
            priority = 50,
            markers = listOf(
                "medal display",
                "achievement stars",
                "view rewards",
                "no bonus available"
            ),
            isRecoverablePanel = true,
            closeEdges = listOf(
                UiEdge(ScreenId.HUD_MAIN, UiAction.PressBack),
                UiEdge(ScreenId.HUD_MAIN, UiAction.TapFrac(0.918f, 0.068f, "BattleAch:x"))
            )
        ),
        ScreenNode(
            id = ScreenId.RETURN_CHALLENGE,
            priority = 50,
            markers = listOf(
                "return event",
                "total logins",
                "challenge quest",
                "return pass",
                "return to battle"
            ),
            isRecoverablePanel = true,
            closeEdges = listOf(
                UiEdge(ScreenId.HUD_MAIN, UiAction.PressBack),
                UiEdge(ScreenId.HUD_MAIN, UiAction.TapFrac(0.935f, 0.100f, "ReturnChal:x"))
            )
        ),
        ScreenNode(
            id = ScreenId.KAFRA_PLUS,
            priority = 50,
            markers = listOf(
                "kafra vip",
                "sweet encouragement",
                "heartfelt wish",
                "special connection",
                "view privilege"
            ),
            isRecoverablePanel = true,
            closeEdges = listOf(
                UiEdge(ScreenId.HUD_MAIN, UiAction.PressBack),
                UiEdge(ScreenId.HUD_MAIN, UiAction.TapFrac(0.918f, 0.068f, "KafraPlus:x"))
            )
        ),
        ScreenNode(
            id = ScreenId.AMAZING_EVENTS,
            priority = 50,
            markers = listOf(
                "novice giving back",
                "daily diamonds",
                "instantly unlock",
                "novice chest"
            ),
            isRecoverablePanel = true,
            closeEdges = listOf(
                UiEdge(ScreenId.HUD_MAIN, UiAction.PressBack),
                UiEdge(ScreenId.HUD_MAIN, UiAction.TapFrac(0.888f, 0.268f, "AmazingEvents:x"))
            )
        ),
        ScreenNode(
            id = ScreenId.PACK_COLLECTION,
            priority = 50,
            markers = listOf(
                "growth support pack",
                "activity overview",
                "permanent limited purchase",
                "match preparation pack",
                "companion special pack",
                "snow boost pack"
            ),
            isRecoverablePanel = true,
            closeEdges = listOf(
                UiEdge(ScreenId.HUD_MAIN, UiAction.PressBack),
                UiEdge(ScreenId.HUD_MAIN, UiAction.TapFrac(0.922f, 0.148f, "PackCol:x"))
            )
        ),
        // Halaman event Frostbound Exploration (ada tombol "Open x1/x5" yang membelanjakan diamond).
        // Tanpa node ini halamannya terbaca HUD_MAIN gara-gara menu "Snowland Quest" memuat "quest",
        // sehingga bot terus men-tap di atasnya (terjadi live di MuMu 2026-12-13).
        // Penandanya sengaja PASANGAN label menu kiri, yang tampil di semua tab:
        //   - "frostbound" tidak boleh dipakai, itu juga label ikon di toolbar HUD.
        //   - Satu label saja bisa muncul di pita News atau daftar quest saat HUD sebenarnya bersih.
        //   - Tiga pasangan, supaya label tab aktif (bertumpuk hiasan lonceng) boleh luput dari OCR.
        //   - "Current Prize" dan "Skip Animation" ada di y > CHAT_TOP_FRAC, jadi tak pernah terbaca.
        // X didahulukan karena Back di HUD memunculkan dialog keluar game; Back hanya dipakai kalau
        // halamannya masih terbaca terbuka. Posisi X diukur dari screenshot, BELUM diuji tap live.
        ScreenNode(
            id = ScreenId.FROSTBOUND_EVENT,
            priority = 50,
            markers = emptyList(),
            allWordCombos = listOf(
                listOf("winter fortune", "snow shop"),
                listOf("winter fortune", "snowland"),
                listOf("snow shop", "snowland")
            ),
            isRecoverablePanel = true,
            closeEdges = listOf(
                UiEdge(ScreenId.HUD_MAIN, UiAction.TapFrac(0.948f, 0.140f, "Frostbound:x")),
                UiEdge(ScreenId.HUD_MAIN, UiAction.PressBack)
            )
        ),
        ScreenNode(
            id = ScreenId.CHAT_PANEL,
            priority = 60,
            markers = listOf("private chat"),
            allWordCombos = listOf(listOf("nearby", "recruit", "system")),
            isRecoverablePanel = true,
            closeEdges = listOf(
                UiEdge(ScreenId.HUD_MAIN, UiAction.PressBack),
                UiEdge(ScreenId.HUD_MAIN, UiAction.TapFrac(0.474f, 0.498f, "Chat:collapse"))
            )
        ),
        ScreenNode(
            id = ScreenId.FRIENDS_PANEL,
            priority = 50,
            markers = listOf(
                "search friends list",
                "starred friends",
                "request list",
                "blocked list",
                "recent contacts"
            ),
            isRecoverablePanel = true,
            closeEdges = listOf(
                UiEdge(ScreenId.HUD_MAIN, UiAction.PressBack),
                UiEdge(ScreenId.HUD_MAIN, UiAction.TapFrac(0.945f, 0.068f, "Friends:x"))
            )
        ),
        ScreenNode(
            id = ScreenId.MAIL_PANEL,
            priority = 50,
            markers = listOf("the rox team", "validity:", "return pass reward"),
            allWordCombos = listOf(listOf("mail", "system", "claimed")),
            isRecoverablePanel = true,
            closeEdges = listOf(
                UiEdge(ScreenId.HUD_MAIN, UiAction.PressBack),
                UiEdge(ScreenId.HUD_MAIN, UiAction.TapFrac(0.914f, 0.097f, "Mail:x"))
            )
        ),
        ScreenNode(
            id = ScreenId.CAMERA_MODE,
            priority = 45,
            markers = emptyList(),
            allWordCombos = listOf(listOf("free", "lock")),
            isRecoverablePanel = true,
            closeEdges = listOf(
                UiEdge(ScreenId.HUD_MAIN, UiAction.PressBack)
            )
        ),

        // ── Layar dasar (HUD utama game) ──
        ScreenNode(
            id = ScreenId.HUD_MAIN,
            priority = 10,
            markers = listOf("gardening", "backpack", "quest", "world"),
            isRecoverablePanel = false,
            closeEdges = emptyList(),
            openEdges = listOf(
                UiEdge(ScreenId.LIFE_SKILLS, UiAction.TapFrac(0.728f, 0.667f, "HUD:life")),
                UiEdge(ScreenId.ODIN_BLESSING, UiAction.TapFrac(0.255f, 0.118f, "HUD:odin")),
                UiEdge(ScreenId.REGION_MAP, UiAction.TapFrac(0.922f, 0.181f, "HUD:minimap")),
                UiEdge(ScreenId.CHARACTER_PROFILE, UiAction.TapFrac(0.062f, 0.110f, "HUD:profile")),
                UiEdge(ScreenId.BACKPACK, UiAction.TapFrac(0.892f, 0.368f, "HUD:backpack")),
                UiEdge(ScreenId.GUILD, UiAction.TapFrac(0.728f, 0.544f, "HUD:guild")),
                UiEdge(ScreenId.MOUNT, UiAction.TapFrac(0.799f, 0.544f, "HUD:mount")),
                UiEdge(ScreenId.SKILLS, UiAction.TapFrac(0.871f, 0.544f, "HUD:skills")),
                UiEdge(ScreenId.WARDROBE, UiAction.TapFrac(0.942f, 0.544f, "HUD:wardrobe")),
                UiEdge(ScreenId.SETTINGS, UiAction.TapFrac(0.942f, 0.924f, "HUD:settings"))
            )
        )
    ).sortedByDescending { it.priority }

    private val nodeById: Map<ScreenId, ScreenNode> = nodes.associateBy { it.id }

    fun getNode(id: ScreenId): ScreenNode? = nodeById[id]

    /**
     * Cocokkan teks OCR (sudah di-lowercase dan tanpa pita chat) ke node graf UI
     * berdasarkan prioritas tertinggi lebih dulu.
     */
    fun identify(joinedLower: String): Identification {
        if (joinedLower.isBlank()) return Identification(ScreenId.UNKNOWN, null)
        for (node in nodes) {
            node.markers.firstOrNull { it in joinedLower }?.let { marker ->
                return Identification(node.id, marker)
            }
            for (combo in node.allWordCombos) {
                if (combo.all { it in joinedLower }) {
                    return Identification(node.id, combo.joinToString("+"))
                }
            }
        }
        return Identification(ScreenId.UNKNOWN, null)
    }

    fun isStuckPanel(joinedLower: String): Boolean {
        val id = identify(joinedLower).screen
        return nodeById[id]?.isRecoverablePanel == true
    }

    fun isGamePopup(joinedLower: String): Boolean =
        identify(joinedLower).screen == ScreenId.GAME_POPUP

    /**
     * Cari jalur keluar terpendek dari [from] menuju [target] menggunakan BFS
     * di atas edge keluar ([ScreenNode.closeEdges]).
     */
    fun shortestExitPath(from: ScreenId, target: ScreenId = ScreenId.HUD_MAIN): List<UiEdge> {
        if (from == target || from == ScreenId.UNKNOWN) return emptyList()
        val visited = hashSetOf(from)
        val queue = ArrayDeque<Pair<ScreenId, List<UiEdge>>>()
        queue.add(from to emptyList())

        while (queue.isNotEmpty()) {
            val (cur, path) = queue.removeFirst()
            val node = nodeById[cur] ?: continue
            // Evaluasi edge utama (index 0) terlebih dahulu, baru alternatif jika ada.
            for (edge in node.closeEdges) {
                if (edge.to == target) return path + edge
                if (visited.add(edge.to)) {
                    queue.add(edge.to to (path + edge))
                }
            }
        }
        return emptyList()
    }

    /** Aksi cadangan (mis. tap tombol X) jika aksi keluar utama belum menutup panel. */
    fun fallbackCloseAction(from: ScreenId): UiAction? =
        nodeById[from]?.closeEdges?.getOrNull(1)?.action

    /**
     * Deteksi darurat tombol tutup pink (lingkaran pink besar + tanda silang putih di tengah)
     * di pojok kanan atas layar jika muncul modal/event baru yang belum terdaftar di graf.
     * Sengaja menolak titik notifikasi merah kecil (w/h < 28px) dan mensyaratkan piksel putih di tengah.
     */
    fun findPinkCloseButton(bitmap: Bitmap): Pair<Float, Float>? {
        val w = bitmap.width
        val h = bitmap.height
        val xStart = (w * 0.65f).toInt().coerceIn(0, w - 1)
        val xEnd = (w * 0.98f).toInt().coerceIn(xStart + 1, w)
        val yStart = (h * 0.04f).toInt().coerceIn(0, h - 1)
        val yEnd = (h * 0.38f).toInt().coerceIn(yStart + 1, h)

        val rw = xEnd - xStart
        val rh = yEnd - yStart
        if (rw < 30 || rh < 30) return null

        val pixels = IntArray(rw * rh)
        bitmap.getPixels(pixels, 0, rw, xStart, yStart, rw, rh)

        val step = 2
        val gw = (rw + step - 1) / step
        val gh = (rh + step - 1) / step
        val pinkMask = BooleanArray(gw * gh)

        for (gy in 0 until gh) {
            val py = gy * step
            for (gx in 0 until gw) {
                val px = gx * step
                val c = pixels[py * rw + px]
                val r = (c shr 16) and 0xff
                val g = (c shr 8) and 0xff
                val b = c and 0xff
                // Pink tombol X ROX: merah tinggi, hijau rendah-sedang, biru sedang-tinggi, jelas > hijau
                if (r >= 210 && g in 55..155 && b >= 110 && (r - g) >= 70) {
                    pinkMask[gy * gw + gx] = true
                }
            }
        }

        // Flood-fill komponen terhubung terbesar dari piksel pink
        val visited = BooleanArray(gw * gh)
        var bestCount = 0
        var bestMinX = Int.MAX_VALUE
        var bestMaxX = Int.MIN_VALUE
        var bestMinY = Int.MAX_VALUE
        var bestMaxY = Int.MIN_VALUE
        val q = IntArray(gw * gh)

        for (idx in pinkMask.indices) {
            if (!pinkMask[idx] || visited[idx]) continue
            var head = 0
            var tail = 0
            q[tail++] = idx
            visited[idx] = true
            var count = 0
            var minX = Int.MAX_VALUE
            var maxX = Int.MIN_VALUE
            var minY = Int.MAX_VALUE
            var maxY = Int.MIN_VALUE

            while (head < tail) {
                val cur = q[head++]
                val cx = cur % gw
                val cy = cur / gw
                count++
                if (cx < minX) minX = cx
                if (cx > maxX) maxX = cx
                if (cy < minY) minY = cy
                if (cy > maxY) maxY = cy

                val neighbors = intArrayOf(cur - 1, cur + 1, cur - gw, cur + gw)
                for (nb in neighbors) {
                    if (nb < 0 || nb >= gw * gh || visited[nb] || !pinkMask[nb]) continue
                    val nx = nb % gw
                    if (kotlin.math.abs(nx - cx) > 1) continue
                    visited[nb] = true
                    q[tail++] = nb
                }
            }

            if (count > bestCount) {
                bestCount = count
                bestMinX = minX
                bestMaxX = maxX
                bestMinY = minY
                bestMaxY = maxY
            }
        }

        val boxW = (bestMaxX - bestMinX + 1) * step
        val boxH = (bestMaxY - bestMinY + 1) * step
        if (bestCount < 45 || boxW < 28 || boxH < 28 || boxW > 95 || boxH > 95) {
            return null
        }

        // Pastikan ada piksel putih silang "X" di bagian dalam bounding box
        val cxRel = ((bestMinX + bestMaxX) * step) / 2
        val cyRel = ((bestMinY + bestMaxY) * step) / 2
        var whiteCount = 0
        for (dy in -10..10 step 2) {
            for (dx in -10..10 step 2) {
                val px = (cxRel + dx).coerceIn(0, rw - 1)
                val py = (cyRel + dy).coerceIn(0, rh - 1)
                val c = pixels[py * rw + px]
                val r = (c shr 16) and 0xff
                val g = (c shr 8) and 0xff
                val b = c and 0xff
                if (r >= 225 && g >= 225 && b >= 225) whiteCount++
            }
        }
        if (whiteCount < 4) return null

        return (xStart + cxRel).toFloat() to (yStart + cyRel).toFloat()
    }

    // ── Deteksi positif HUD_MAIN (tahan update ROX / ikon event baru) ──────
    // Terkalibrasi pada screenshot 720p live: HUD memiliki bar HP hijau ~21-23% di
    // (0.12..0.22, 0.055..0.095), sedangkan panel modal/chat/encyclopedia = 0.0%.
    internal const val HUD_HP_GREEN_THRESHOLD = 0.08
    internal const val DARK_SCREEN_LUM_THRESHOLD = 22.0

    internal fun hpBarGreenRatio(pixels: IntArray, w: Int, h: Int): Double {
        if (w <= 0 || h <= 0 || pixels.size < w * h) return 0.0
        var green = 0
        var tot = 0
        var y = 0
        while (y < h) {
            val rowOff = y * w
            var x = 0
            while (x < w) {
                val c = pixels[rowOff + x]
                val r = (c shr 16) and 0xff
                val g = (c shr 8) and 0xff
                val b = c and 0xff
                tot++
                if (g >= 140 && (g - r) >= 35 && (g - b) >= 45) green++
                x += 2
            }
            y += 2
        }
        return if (tot == 0) 0.0 else green.toDouble() / tot.toDouble()
    }

    internal fun isDarkPixels(pixels: IntArray, w: Int, h: Int): Boolean {
        if (w <= 0 || h <= 0 || pixels.size < w * h) return false
        var lumSum = 0.0
        var n = 0
        var y = 0
        while (y < h) {
            val rowOff = y * w
            var x = 0
            while (x < w) {
                val c = pixels[rowOff + x]
                val r = (c shr 16) and 0xff
                val g = (c shr 8) and 0xff
                val b = c and 0xff
                lumSum += 0.299 * r + 0.587 * g + 0.114 * b
                n++
                x += 24
            }
            y += 24
        }
        return n > 0 && (lumSum / n) < DARK_SCREEN_LUM_THRESHOLD
    }

    internal fun isExpectedHudOverlayText(lower: String): Boolean {
        if (lower.isEmpty()) return false
        return listOf(
            "submit", "fly wing", "confirm", "captcha",
            "skip", "resurrect", "accept all", "bounty quest", "today's mission"
        ).any { it in lower }
    }

    internal fun isUnknownModalState(
        hpBarVisible: Boolean,
        isDarkScreen: Boolean,
        hasPinkClose: Boolean,
        nonChatLower: String
    ): Boolean {
        if (isDarkScreen || hpBarVisible) return false
        if (isExpectedHudOverlayText(nonChatLower)) return false
        if (hasPinkClose) return true
        return identify(nonChatLower).screen == ScreenId.UNKNOWN && nonChatLower.trim().length >= 12
    }

    /** True jika bar HP hijau di kiri atas HUD terlihat (tanda layar berada di HUD utama). */
    fun hasHudHpBar(bitmap: Bitmap): Boolean {
        val w = bitmap.width; val h = bitmap.height
        val x0 = (w * 0.12f).toInt().coerceIn(0, w - 1)
        val y0 = (h * 0.055f).toInt().coerceIn(0, h - 1)
        val x1 = (w * 0.22f).toInt().coerceIn(x0 + 1, w)
        val y1 = (h * 0.095f).toInt().coerceIn(y0 + 1, h)
        val cw = x1 - x0; val ch = y1 - y0
        val buf = IntArray(cw * ch)
        bitmap.getPixels(buf, 0, cw, x0, y0, cw, ch)
        return hpBarGreenRatio(buf, cw, ch) >= HUD_HP_GREEN_THRESHOLD
    }

    /** True jika area tengah layar sangat gelap (transisi/loading antar map). */
    fun isLoadingOrDarkScreen(bitmap: Bitmap): Boolean {
        val w = bitmap.width; val h = bitmap.height
        val x0 = (w * 0.20f).toInt().coerceIn(0, w - 1)
        val y0 = (h * 0.20f).toInt().coerceIn(0, h - 1)
        val x1 = (w * 0.80f).toInt().coerceIn(x0 + 1, w)
        val y1 = (h * 0.80f).toInt().coerceIn(y0 + 1, h)
        val cw = x1 - x0; val ch = y1 - y0
        val buf = IntArray(cw * ch)
        bitmap.getPixels(buf, 0, cw, x0, y0, cw, ch)
        return isDarkPixels(buf, cw, ch)
    }

    /** True jika ada modal/event baru tak dikenal menutupi bar HP HUD. */
    fun isUnknownModalCoveringHud(bitmap: Bitmap, nonChatLower: String): Boolean {
        val isDark = isLoadingOrDarkScreen(bitmap)
        if (isDark) return false
        val hpVisible = hasHudHpBar(bitmap)
        if (hpVisible) return false
        val hasPinkClose = findPinkCloseButton(bitmap) != null
        return isUnknownModalState(
            hpBarVisible = false,
            isDarkScreen = false,
            hasPinkClose = hasPinkClose,
            nonChatLower = nonChatLower
        )
    }
}
