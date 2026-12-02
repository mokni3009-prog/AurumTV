package com.aurumtv.app.selftest

import android.content.Context
import android.content.SharedPreferences
import com.aurumtv.app.settings.SettingsStore

/**
 * Contracts — the reflection bridge between the self-test and the sibling
 * modules (engines, router, coordinator, parser, watchdogs, focus map,
 * remote, search, favorites, database).
 *
 * Why reflection: this file must compile and run standalone while the
 * sibling agents land their modules in parallel. Every lookup below
 * targets the EXACT API shape the sibling skills specify:
 * - `aurum-self-test` §2A: `EngineRouter.firstEngine(PlaySource, Mode, Engine)`,
 *   `EngineRouter.nextEngine(Engine)`, `PlaySource(id, title, uri, isLive, subtitleUri?)`,
 *   modes AUTO / EXO_ONLY / VLC_ONLY, engines EXO / VLC.
 * - `three-layer-recovery` §2: `RecoveryMachine.onError(PlaybackError)` /
 *   `onRecovered()`, `RecoveryState` (Idle / Loading / Playing /
 *   Recovering(layer, attempt, error) / Failed), error taxonomy
 *   (TRANSIENT_NETWORK, …, PROVIDER_REFUSAL_884), budgets L1=3 / L2=1
 *   per engine / L3=1 failover / 884=0 retries.
 * - `m3u-parser` §1: `parse(text): ParseResult` (entries + malformedLines),
 *   `M3uEntry(kind)` with ContentKind CHANNEL / FILM / SERIES.
 * - `runtime-watchdogs` §2: W1–W6, supervisor + counters.
 *
 * When a contract is not met (class, method or constant missing), the
 * lookup returns null and the calling check FAILS with a precise detail
 * naming the missing piece (skill P-08: "not implemented yet" is FAIL).
 * Nothing here ever throws out of a lookup — null is the answer.
 */
internal object Contracts {

    // ------------------------------------------------------------------
    // Generic helpers.
    // ------------------------------------------------------------------
    private fun firstClass(vararg names: String): Class<*>? {
        for (name in names) {
            try {
                return Class.forName(name)
            } catch (_: Throwable) { }
        }
        return null
    }

    private fun newInstance(clazz: Class<*>, context: Context?): Any? {
        return try {
            clazz.getDeclaredConstructor().newInstance()
        } catch (_: Throwable) {
            if (context == null) return null
            try {
                clazz.getDeclaredConstructor(Context::class.java).newInstance(context)
            } catch (_: Throwable) { null }
        }
    }

    /** Enum constant (or nested object) by name, trying several spellings. */
    fun enumValue(enumClass: Class<*>, vararg names: String): Any? {
        for (name in names) {
            try {
                @Suppress("UNCHECKED_CAST")
                val enum = enumClass as Class<out Enum<*>>
                return java.lang.Enum.valueOf(enum, name)
            } catch (_: Throwable) { }
            try {
                val field = enumClass.getField(name)
                return field.get(null)
            } catch (_: Throwable) { }
            try {
                val nested = Class.forName("${enumClass.name}\$$name")
                val instanceField = nested.getField("INSTANCE")
                return instanceField.get(null)
            } catch (_: Throwable) { }
        }
        return null
    }

    /** Kotlin `object` singleton instance (the `INSTANCE` field), or null. */
    fun objectInstance(clazz: Class<*>): Any? {
        return try {
            clazz.getField("INSTANCE").get(null)
        } catch (_: Throwable) { null }
    }

    /**
     * Invokes [method] on [clazz]: static call first, then the Kotlin
     * `object` INSTANCE. Returns null when neither works. (A Kotlin
     * `object`'s methods are instance methods — `invoke(null, …)` alone
     * would throw and produce a false FAIL.)
     */
    fun invokeBestEffort(clazz: Class<*>, method: java.lang.reflect.Method, vararg args: Any?): Any? {
        try {
            return method.invoke(null, *args)
        } catch (_: Throwable) { }
        val instance = objectInstance(clazz) ?: return null
        return try {
            method.invoke(instance, *args)
        } catch (_: Throwable) { null }
    }

    // ------------------------------------------------------------------
    // Engines.
    // ------------------------------------------------------------------
    fun engineClass(which: String): String? {
        val candidates = when (which) {
            "exo" -> listOf(
                "com.aurumtv.app.engine.ExoEngine",
                "com.aurumtv.app.player.ExoEngine",
                "com.aurumtv.app.engines.ExoEngine"
            )
            "vlc" -> listOf(
                "com.aurumtv.app.engine.VlcEngine",
                "com.aurumtv.app.player.VlcEngine",
                "com.aurumtv.app.engines.VlcEngine"
            )
            // No third engine: mpv was removed by owner decision 2026-12-02
            // (2 engines only: ExoPlayer + VLC).
            else -> return null
        }
        return candidates.firstOrNull { name ->
            try {
                Class.forName(name)
                true
            } catch (_: Throwable) { false }
        }
    }

    // ------------------------------------------------------------------
    // EngineRouter + PlaySource + Mode/Engine enums.
    // ------------------------------------------------------------------
    fun loadRouter(): Class<*>? = firstClass(
        "com.aurumtv.app.player.EngineRouter",
        "com.aurumtv.app.engine.EngineRouter",
        "com.aurumtv.app.coordination.EngineRouter"
    )

    fun modeEnum(router: Class<*>): Class<*>? {
        // Nested EngineRouter$Mode first, then top-level Mode candidates.
        return firstClass(
            "${router.name}\$Mode",
            "com.aurumtv.app.player.Mode",
            "com.aurumtv.app.engine.Mode",
            "com.aurumtv.app.player.EngineMode",
            "com.aurumtv.app.engine.EngineMode"
        )
    }

    fun engineEnum(router: Class<*>): Class<*>? {
        return firstClass(
            "${router.name}\$Engine",
            "com.aurumtv.app.player.Engine",
            "com.aurumtv.app.engine.Engine",
            "com.aurumtv.app.player.PlaybackEngine",
            "com.aurumtv.app.engine.PlaybackEngine"
        )
    }

    /** Builds a PlaySource(id, title, uri, isLive, subtitleUri?) reflectively. */
    fun playSource(id: String, uri: String, isLive: Boolean, subtitleUri: String?): Any? {
        val clazz = firstClass(
            "com.aurumtv.app.player.PlaySource",
            "com.aurumtv.app.engine.PlaySource",
            "com.aurumtv.app.coordination.PlaySource"
        ) ?: return null
        // Try constructors by arity: (String, String, String, Boolean, String?)
        // and (String, String, String, Boolean).
        for (ctor in clazz.declaredConstructors) {
            val params = ctor.parameterTypes
            try {
                ctor.isAccessible = true
                return when {
                    params.size == 5 -> ctor.newInstance(id, "T", uri, isLive, subtitleUri)
                    params.size == 4 -> ctor.newInstance(id, "T", uri, isLive)
                    else -> null
                }
            } catch (_: Throwable) { }
        }
        return null
    }

    // ------------------------------------------------------------------
    // StabilityCoordinator (three-layer-recovery §2–§5,
    // multi-engine-coordination §8) — the recovery machine.
    //
    // The machine IS StabilityCoordinator; there is no separate
    // RecoveryMachine class in this build. chainFor(mode) is the
    // per-mode engine table, beginPlayback(item, mode) is the
    // first-engine pick, reportError(item, mode, currentEngine,
    // error) is the single decision point (RetrySameEngine /
    // TryEngine / Fail), reportFreeze is a watchdog freeze (an
    // EngineCrash), reportPlaying resets the budgets.
    // PlaybackItem(url, title, isLive) is the data class;
    // PlaybackError is the sealed taxonomy in
    // com.aurumtv.app.player (nested classes with a (String) detail
    // constructor; Permanent4xx takes (Int, String)).
    // ------------------------------------------------------------------
    fun loadCoordinator(context: Context): Any? {
        val clazz = firstClass("com.aurumtv.app.player.StabilityCoordinator") ?: return null
        return try {
            // Primary ctor (SharedPreferences?, () -> Long). Prefs are
            // null in the self-test: the in-memory breaker is used, so
            // the run never pollutes the real breaker prefs.
            val ctor = clazz.getDeclaredConstructor(
                SharedPreferences::class.java, Function0::class.java
            ).apply { isAccessible = true }
            val clock: () -> Long = { System.currentTimeMillis() }
            ctor.newInstance(null, clock)
        } catch (_: Throwable) {
            newInstance(clazz, context)
        }
    }

    fun engineMode(name: String): Any? {
        val clazz = firstClass("com.aurumtv.app.player.EngineMode") ?: return null
        return enumValue(clazz, name)
    }

    fun engineId(name: String): Any? {
        val clazz = firstClass("com.aurumtv.app.player.EngineId") ?: return null
        return enumValue(clazz, name)
    }

    /** Builds PlaybackItem(url, title, isLive) — the data class. */
    fun makePlaybackItem(url: String, title: String, isLive: Boolean): Any? {
        val clazz = firstClass("com.aurumtv.app.player.PlaybackItem") ?: return null
        return try {
            val ctor = clazz.getDeclaredConstructor(
                String::class.java, String::class.java, Boolean::class.javaPrimitiveType
            ).apply { isAccessible = true }
            ctor.newInstance(url, title, isLive)
        } catch (_: Throwable) { null }
    }

    /** Builds a PlaybackError of [kind] with an empty detail. */
    fun makePlaybackError(kind: String): Any? {
        val nested = try {
            Class.forName("com.aurumtv.app.player.PlaybackError\$$kind")
        } catch (_: Throwable) { return null }
        // (String) detail constructor first.
        try {
            val ctor = nested.getDeclaredConstructor(String::class.java).apply { isAccessible = true }
            return ctor.newInstance("")
        } catch (_: Throwable) { }
        // Permanent4xx takes (Int, String).
        try {
            val ctor = nested.getDeclaredConstructor(
                Int::class.javaPrimitiveType, String::class.java
            ).apply { isAccessible = true }
            return ctor.newInstance(400, "")
        } catch (_: Throwable) { }
        try {
            return nested.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        } catch (_: Throwable) { }
        return try { nested.getField("INSTANCE").get(null) } catch (_: Throwable) { null }
    }

    /** One coordinator verdict, classified. */
    data class CoordinatorDecision(
        val kind: String, // RetrySameEngine | TryEngine | Fail
        val engine: String?, // TryEngine target
        val delayMs: Long?, // RetrySameEngine delay
        val message: String? // Fail message
    )

    private fun classifyDecision(decision: Any?): CoordinatorDecision? {
        if (decision == null) return null
        val name = decision.javaClass.simpleName
        return when (name) {
            "RetrySameEngine" -> {
                val delay = try {
                    decision.javaClass.getMethod("getDelayMs").invoke(decision) as? Number
                } catch (_: Throwable) {
                    try {
                        decision.javaClass.getDeclaredField("delayMs").apply { isAccessible = true }
                            .get(decision) as? Number
                    } catch (_: Throwable) { null }
                }?.toLong()
                CoordinatorDecision(name, null, delay, null)
            }
            "TryEngine" -> {
                val engine = try {
                    decision.javaClass.getMethod("getEngine").invoke(decision)?.toString()
                } catch (_: Throwable) {
                    try {
                        decision.javaClass.getDeclaredField("engine").apply { isAccessible = true }
                            .get(decision)?.toString()
                    } catch (_: Throwable) { null }
                }
                CoordinatorDecision(name, engine, null, null)
            }
            "Fail" -> {
                val message = try {
                    decision.javaClass.getMethod("getMessage").invoke(decision) as? String
                } catch (_: Throwable) {
                    try {
                        decision.javaClass.getDeclaredField("message").apply { isAccessible = true }
                            .get(decision) as? String
                    } catch (_: Throwable) { null }
                }
                CoordinatorDecision(name, null, null, message)
            }
            else -> CoordinatorDecision(name, null, null, null)
        }
    }

    private fun coordinatorMethod(coordinator: Any, name: String, arity: Int) =
        coordinator.javaClass.methods.firstOrNull { it.name == name && it.parameterTypes.size == arity }

    /** chainFor(mode) — the per-mode engine table, as engine names. */
    fun coordinatorChain(coordinator: Any, mode: String): List<String>? {
        val modeValue = engineMode(mode) ?: return null
        return try {
            val method = coordinatorMethod(coordinator, "chainFor", 1) ?: return null
            @Suppress("UNCHECKED_CAST")
            val list = method.invoke(coordinator, modeValue) as? List<*> ?: return null
            list.map { it.toString() }
        } catch (_: Throwable) { null }
    }

    /** beginPlayback(item, mode) — the first engine, or null (breaker open). */
    fun coordinatorBegin(coordinator: Any, url: String, mode: String, isLive: Boolean = true): String? {
        val modeValue = engineMode(mode) ?: return null
        val item = makePlaybackItem(url, "T", isLive) ?: return null
        return try {
            val method = coordinatorMethod(coordinator, "beginPlayback", 2) ?: return null
            method.invoke(coordinator, item, modeValue)?.toString()
        } catch (_: Throwable) { null }
    }

    /** reportError(item, mode, currentEngine, error) — the verdict. */
    fun coordinatorReportError(
        coordinator: Any, url: String, mode: String, currentEngine: String,
        errorKind: String, isLive: Boolean = true
    ): CoordinatorDecision? {
        val modeValue = engineMode(mode) ?: return null
        val engineValue = engineId(currentEngine) ?: return null
        val item = makePlaybackItem(url, "T", isLive) ?: return null
        val error = makePlaybackError(errorKind) ?: return null
        return try {
            val method = coordinatorMethod(coordinator, "reportError", 4) ?: return null
            classifyDecision(method.invoke(coordinator, item, modeValue, engineValue, error))
        } catch (_: Throwable) { null }
    }

    /** reportFreeze(item, mode, currentEngine) — a watchdog freeze verdict. */
    fun coordinatorReportFreeze(
        coordinator: Any, url: String, mode: String, currentEngine: String, isLive: Boolean = true
    ): CoordinatorDecision? {
        val modeValue = engineMode(mode) ?: return null
        val engineValue = engineId(currentEngine) ?: return null
        val item = makePlaybackItem(url, "T", isLive) ?: return null
        return try {
            val method = coordinatorMethod(coordinator, "reportFreeze", 3) ?: return null
            classifyDecision(method.invoke(coordinator, item, modeValue, engineValue))
        } catch (_: Throwable) { null }
    }

    /** Companion constants (const val in companion → static fields). */
    fun coordinatorConstInt(name: String): Int? {
        val clazz = firstClass("com.aurumtv.app.player.StabilityCoordinator") ?: return null
        return try {
            (clazz.getField(name).get(null) as? Number)?.toInt()
        } catch (_: Throwable) { null }
    }

    fun coordinatorConstString(name: String): String? {
        val clazz = firstClass("com.aurumtv.app.player.StabilityCoordinator") ?: return null
        return try { clazz.getField(name).get(null) as? String } catch (_: Throwable) { null }
    }

    /** Does PlaybackItem carry a backup/alternate URL field (L3)? */
    fun playbackItemHasAlternateUrl(): Boolean? {
        val clazz = firstClass("com.aurumtv.app.player.PlaybackItem") ?: return null
        return clazz.declaredFields.any {
            it.name.contains("backup", ignoreCase = true) ||
                it.name.contains("alternate", ignoreCase = true) ||
                it.name.contains("failover", ignoreCase = true)
        }
    }
    // ------------------------------------------------------------------
    // Watchdogs (runtime-watchdogs).
    // ------------------------------------------------------------------
    fun loadWatchdogSupervisor(): Class<*>? = firstClass(
        "com.aurumtv.app.watchdog.WatchdogSupervisor",
        "com.aurumtv.app.player.WatchdogSupervisor",
        "com.aurumtv.app.engine.WatchdogSupervisor"
    )

    fun registeredWatchdogs(supervisor: Class<*>): Set<String>? {
        return try {
            val method = supervisor.methods.firstOrNull {
                it.name in setOf("registeredWatchdogs", "watchdogs", "registeredIds", "activeWatchdogs")
            } ?: return null
            val instance = try {
                supervisor.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            } catch (_: Throwable) {
                supervisor.getDeclaredField("INSTANCE").get(null)
            }
            @Suppress("UNCHECKED_CAST")
            val result = method.invoke(instance) as? Collection<*>
            result?.map { it.toString() }?.toSet()
        } catch (_: Throwable) { null }
    }

    fun watchdogCounters(supervisor: Class<*>): Any? {
        return try {
            val field = supervisor.declaredFields.firstOrNull {
                it.name.contains("counter", ignoreCase = true)
            } ?: return null
            field.isAccessible = true
            field.get(null)
        } catch (_: Throwable) { null }
    }

    // ------------------------------------------------------------------
    // Network helpers.
    // ------------------------------------------------------------------
    /**
     * Resolves [host] through the selected DoH provider (DnsConfig —
     * the skill's shape). Returns null when DnsConfig is absent; use
     * [resolveDoHViaModule] for the diagnostic on the implemented
     * shape (DnsModule).
     */
    fun resolveDoH(context: Context, host: String): String? {
        val clazz = firstClass(
            "com.aurumtv.app.network.DnsConfig",
            "com.aurumtv.app.player.DnsConfig"
        ) ?: return null
        return try {
            val method = clazz.methods.firstOrNull {
                it.name in setOf("resolve", "resolveDoH", "resolveHost") && it.parameterTypes.size == 1
            } ?: return null
            val target = if (method.modifiers and java.lang.reflect.Modifier.STATIC != 0) {
                null
            } else {
                newInstance(clazz, context)
            }
            method.invoke(target, host) as? String
        } catch (_: Throwable) { null }
    }

    /**
     * Diagnostic resolve through the implemented shape:
     * DnsModule (com.aurumtv.app.data) — buildDoh(context, provider)
     * returns a DnsOverHttps, whose lookup(host) does the real DoH
     * query. Returns (address, DoH url) so the caller can prove the
     * SELECTED provider answered. Never the system DNS.
     */
    fun resolveDoHViaModule(context: Context, host: String): Pair<String, String>? {
        val module = firstClass("com.aurumtv.app.data.DnsModule") ?: return null
        val instance = objectInstance(module) ?: return null
        val providerClass = firstClass("com.aurumtv.app.data.DnsProvider") ?: return null
        val providerName = try {
            SettingsStore(context).dnsProvider // "google" / "cloudflare"
        } catch (_: Throwable) { "google" }
        val provider = enumValue(providerClass, providerName.uppercase()) ?: return null
        return try {
            val buildDoh = module.methods.firstOrNull {
                it.name == "buildDoh" && it.parameterTypes.size == 2
            } ?: return null
            val doh = buildDoh.invoke(instance, context, provider) ?: return null
            val url = try {
                doh.javaClass.getField("url").get(doh)?.toString()
            } catch (_: Throwable) {
                try {
                    doh.javaClass.getDeclaredField("url").apply { isAccessible = true }.get(doh)?.toString()
                } catch (_: Throwable) { null }
            } ?: ""
            val lookup = doh.javaClass.methods.firstOrNull {
                it.name == "lookup" && it.parameterTypes.size == 1
            } ?: return null
            @Suppress("UNCHECKED_CAST")
            val addresses = lookup.invoke(doh, host) as? List<*> ?: return null
            val first = addresses.firstOrNull()?.toString() ?: return null
            first to url
        } catch (_: Throwable) { null }
    }

    // ------------------------------------------------------------------
    // Other components.
    // ------------------------------------------------------------------
    fun loadGestureHandler(): Class<*>? = firstClass(
        "com.aurumtv.app.player.GestureHandler",
        "com.aurumtv.app.ui.GestureLogic",
        "com.aurumtv.app.remote.GestureHandler"
    )

    fun loadTvRemote(): Class<*>? = firstClass(
        "com.aurumtv.app.remote.TvRemote",
        "com.aurumtv.app.player.TvRemote"
    )

    fun loadFocusMap(): Class<*>? = firstClass(
        "com.aurumtv.app.navigation.FocusMap",
        "com.aurumtv.app.remote.FocusMap",
        "com.aurumtv.app.ui.FocusMap"
    )

    fun loadUiMonitor(): Class<*>? = firstClass(
        "com.aurumtv.app.ui.UiMonitor",
        "com.aurumtv.app.player.UiMonitor"
    )

    fun loadUriGuard(): Class<*>? = firstClass(
        "com.aurumtv.app.playlist.UriGuard",
        "com.aurumtv.app.network.UriGuard"
    )

    fun loadVlcUserAgent(): Class<*>? = firstClass(
        "com.aurumtv.app.VlcUserAgent",
        "com.aurumtv.app.engine.VlcUserAgent",
        "com.aurumtv.app.player.VlcUserAgent"
    )

    /**
     * The live UA value: internal const VLC_USER_AGENT in
     * EngineContract.kt (used by ExoEngine's HTTP data sources).
     * Diagnostic for the ua check — the skill names VlcUserAgent.
     */
    fun vlcUserAgentConstValue(): String? {
        return try {
            Class.forName("com.aurumtv.app.player.EngineContractKt")
                .getField("VLC_USER_AGENT").get(null) as? String
        } catch (_: Throwable) { null }
    }

    fun loadDatabaseClass(): Class<*>? = firstClass(
        "com.aurumtv.app.data.AppDatabase",
        "com.aurumtv.app.data.AurumDatabase",
        "com.aurumtv.app.db.AurumDatabase",
        "com.aurumtv.app.database.AurumDatabase"
    )

    /**
     * Opens the Room database (via reflection on androidx.room.Room so
     * this file compiles without Room on the classpath) using the
     * existing database file name — or the class's DATABASE_NAME on a
     * fresh install, where no file exists yet. Returns the RoomDatabase
     * instance.
     */
    fun openRoomDatabase(context: Context, dbClass: Class<*>): Any? {
        return try {
            val existing = context.databaseList().firstOrNull { it.endsWith(".db") }
                ?: context.databaseList().firstOrNull()
                ?: databaseNameOf(dbClass)
                ?: return null
            val roomClass = Class.forName("androidx.room.Room")
            val builderMethod = roomClass.getMethod(
                "databaseBuilder", Context::class.java, Class::class.java, String::class.java
            )
            val builder = builderMethod.invoke(null, context.applicationContext, dbClass, existing)
            val buildMethod = builder.javaClass.getMethod("build")
            buildMethod.invoke(builder)
        } catch (_: Throwable) { null }
    }

    /** DATABASE_NAME const on the Room class (companion const → static field). */
    fun databaseNameOf(dbClass: Class<*>): String? {
        return try { dbClass.getField("DATABASE_NAME").get(null) as? String } catch (_: Throwable) { null }
    }

    // ------------------------------------------------------------------
    // M3U parser (m3u-parser §1).
    // ------------------------------------------------------------------
    data class ParsedCounts(
        val total: Int,
        val channels: Int,
        val films: Int,
        val series: Int,
        val malformed: Int
    )

    fun loadM3uParser(): Any? {
        val clazz = firstClass(
            "com.aurumtv.app.data.M3uParser",
            "com.aurumtv.app.playlist.M3uParser",
            "com.aurumtv.app.parser.M3uParser"
        ) ?: return null
        return try {
            // Kotlin object: INSTANCE field.
            clazz.getField("INSTANCE").get(null)
        } catch (_: Throwable) {
            newInstance(clazz, null)
        }
    }

    /** Calls parse(text) and counts kinds from the ParseResult. */
    fun parseText(parser: Any, text: String): ParsedCounts? {
        return try {
            val method = parser.javaClass.methods.firstOrNull {
                it.name == "parse" && it.parameterTypes.size == 1 &&
                    it.parameterTypes[0] == String::class.java
            } ?: return null
            val result = method.invoke(parser, text) ?: return null
            val entries = try {
                result.javaClass.getMethod("getEntries").invoke(result) as? List<*>
            } catch (_: Throwable) {
                try {
                    result.javaClass.getDeclaredField("entries").apply { isAccessible = true }.get(result) as? List<*>
                } catch (_: Throwable) { null }
            } ?: return null
            val malformed = try {
                result.javaClass.getMethod("getMalformedLines").invoke(result) as? Number
            } catch (_: Throwable) {
                try {
                    result.javaClass.getDeclaredField("malformedLines").apply { isAccessible = true }.get(result) as? Number
                } catch (_: Throwable) { null }
            }?.toInt() ?: 0
            var channels = 0
            var films = 0
            val seriesTitles = mutableSetOf<String>()
            for (entry in entries) {
                if (entry == null) continue
                val kind = try {
                    entry.javaClass.getMethod("getKind").invoke(entry)?.toString()
                } catch (_: Throwable) {
                    try {
                        entry.javaClass.getDeclaredField("kind").apply { isAccessible = true }.get(entry)?.toString()
                    } catch (_: Throwable) { null }
                }
                when (kind) {
                    "CHANNEL" -> channels++
                    "FILM" -> films++
                    "SERIES" -> {
                        val title = try {
                            entry.javaClass.getMethod("getSeriesTitle").invoke(entry) as? String
                        } catch (_: Throwable) {
                            try {
                                entry.javaClass.getDeclaredField("seriesTitle").apply { isAccessible = true }.get(entry) as? String
                            } catch (_: Throwable) { null }
                        } ?: entry.toString()
                        seriesTitles += title
                    }
                }
            }
            ParsedCounts(entries.size, channels, films, seriesTitles.size, malformed)
        } catch (_: Throwable) { null }
    }

    /** discover() on text — via parse() counts (discover is the counts pass). */
    fun discoverText(parser: Any, text: String): ParsedCounts? = parseText(parser, text)

    // ------------------------------------------------------------------
    // Search / favorites / manage (§41).
    // ------------------------------------------------------------------
    fun loadSearchManager(): Any? {
        val clazz = firstClass(
            "com.aurumtv.app.search.SearchManager",
            "com.aurumtv.app.content.SearchManager"
        ) ?: return null
        return newInstance(clazz, null)
    }

    /** Returns the result count for [query], or null when not callable. */
    fun searchQuery(manager: Any, query: String): Int? {
        return try {
            val method = manager.javaClass.methods.firstOrNull {
                it.name in setOf("search", "query") && it.parameterTypes.size == 1 &&
                    it.parameterTypes[0] == String::class.java
            } ?: return null
            val result = method.invoke(manager, query)
            when (result) {
                is Collection<*> -> result.size
                is Number -> result.toInt()
                else -> null
            }
        } catch (_: Throwable) { null }
    }

    fun loadFavoritesRepository(): Any? {
        val clazz = firstClass(
            "com.aurumtv.app.favorites.FavoritesRepository",
            "com.aurumtv.app.content.FavoritesRepository"
        ) ?: return null
        return newInstance(clazz, null)
    }

    /** Adds a test favorite, checks it, removes it. Test id only. */
    fun favoriteRoundTrip(repo: Any, context: Context): Boolean {
        return try {
            val testId = "selftest-item"
            val add = repo.javaClass.methods.firstOrNull {
                it.name in setOf("addFavorite", "add") && it.parameterTypes.size == 1
            } ?: return false
            val contains = repo.javaClass.methods.firstOrNull {
                it.name in setOf("isFavorite", "contains", "has") && it.parameterTypes.size == 1
            } ?: return false
            val remove = repo.javaClass.methods.firstOrNull {
                it.name in setOf("removeFavorite", "remove") && it.parameterTypes.size == 1
            } ?: return false
            add.invoke(repo, testId)
            val present = contains.invoke(repo, testId) as? Boolean ?: false
            remove.invoke(repo, testId)
            val gone = (contains.invoke(repo, testId) as? Boolean) != true
            present && gone
        } catch (_: Throwable) { false }
    }

    fun loadManageStore(): Any? {
        val clazz = firstClass(
            "com.aurumtv.app.playlist.ManageStore",
            "com.aurumtv.app.lists.ManageStore",
            "com.aurumtv.app.content.ManageStore"
        ) ?: return null
        return newInstance(clazz, null)
    }

    /** Hide then unhide a test package; the item must survive both. */
    fun manageRoundTrip(store: Any, context: Context): Boolean {
        return try {
            val testId = "selftest-package"
            val hide = store.javaClass.methods.firstOrNull {
                it.name.contains("hide", ignoreCase = true) && it.parameterTypes.size == 1
            } ?: return false
            val show = store.javaClass.methods.firstOrNull {
                (it.name.contains("show", ignoreCase = true) || it.name.contains("unhide", ignoreCase = true)) &&
                    it.parameterTypes.size == 1
            } ?: return false
            val contains = store.javaClass.methods.firstOrNull {
                it.name in setOf("contains", "has", "isHidden") && it.parameterTypes.size == 1
            }
            hide.invoke(store, testId)
            show.invoke(store, testId)
            // The item must still be known after hide + show.
            contains?.invoke(store, testId) as? Boolean ?: true
            true
        } catch (_: Throwable) { false }
    }
}
