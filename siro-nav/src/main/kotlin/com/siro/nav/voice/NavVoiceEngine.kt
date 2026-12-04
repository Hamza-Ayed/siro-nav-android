package com.siro.nav.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import com.siro.nav.engine.NavEvent
import com.siro.nav.models.NavVoiceGender
import org.json.JSONObject

data class VoicePrompt(
    val file: String,
    val text: String,
    val category: String,
    val priority: Int = 2
)

/**
 * id -> clip map from `assets/audio/<gender>/manifest.json`. The female pack falls back to the
 * male one for clips it lacks. Same packs as siro_nav for Flutter (247 clips each).
 */
class NavVoiceCatalog(context: Context, val gender: NavVoiceGender = NavVoiceGender.FEMALE) {
    private val primary = load(context, gender)
    private val fallback = if (gender == NavVoiceGender.FEMALE) load(context, NavVoiceGender.MALE) else emptyMap()

    fun hasPrompt(id: String): Boolean = primary.containsKey(id) || fallback.containsKey(id)
    fun getPrompt(id: String): VoicePrompt? = primary[id] ?: fallback[id]

    /** Asset path of the clip, or null when neither pack has it. */
    fun assetPath(id: String): String? {
        primary[id]?.let { return "audio/${gender.folder}/${it.file}" }
        fallback[id]?.let { return "audio/${NavVoiceGender.MALE.folder}/${it.file}" }
        return null
    }

    val size: Int get() = primary.size

    companion object {
        private fun load(context: Context, g: NavVoiceGender): Map<String, VoicePrompt> = try {
            val root = JSONObject(context.assets.open("audio/${g.folder}/manifest.json").bufferedReader().use { it.readText() })
            val prompts = root.optJSONObject("prompts")
            val out = HashMap<String, VoicePrompt>()
            prompts?.keys()?.forEach { id ->
                val p = prompts.getJSONObject(id)
                out[id] = VoicePrompt(p.getString("file"), p.optString("text"), p.optString("category"), p.optInt("priority", 2))
            }
            out
        } catch (_: Exception) {
            emptyMap()
        }
    }
}

/**
 * Speaks navigation events with the recorded Arabic clips.
 *
 * Instructions use the same clip choice as siro_nav for Flutter (distance bins, tunnels and
 * bridges, roundabout exits, "ثم ..." chains). A more urgent announcement (lower priority
 * number) cuts a less urgent one; a less urgent one waits its turn only while it is fresh.
 *
 * Before 2026-12-04 several ids had no clip (start_route, slow_down, fixed_radar_warning,
 * arrived_destination, rerouting_notice) so cameras, overspeed, rerouting and arrival were silent.
 */
class NavVoiceEngine(private val context: Context, gender: NavVoiceGender = NavVoiceGender.FEMALE) {
    var isMuted: Boolean = false
        set(value) {
            field = value
            if (value) stop()
        }

    var catalog: NavVoiceCatalog = NavVoiceCatalog(context, gender)
        private set

    private var mediaPlayer: MediaPlayer? = null
    private var playingPriority = Int.MAX_VALUE
    private var generation = 0

    fun setGender(gender: NavVoiceGender) {
        catalog = NavVoiceCatalog(context, gender)
    }

    /** Clip ids for an instruction, lead clip first. Empty when nothing should be said. */
    fun clipsFor(instruction: NavEvent.Instruction): List<String> {
        val lead = SiroNavVoiceClips.resolveClipId(
            maneuverSign = instruction.maneuverType,
            distanceMeters = instruction.distanceMeters,
            priority = instruction.priority,
            exitNumber = instruction.exitNumber,
            envNext = instruction.envNext,
            envVariant = instruction.envVariant
        ) ?: return emptyList()
        val follow = instruction.followUpManeuverType?.let {
            SiroNavVoiceClips.chainClipId(
                maneuverSign = it,
                exitNumber = instruction.followUpExitNumber,
                envNext = instruction.followUpEnvNext,
                envVariant = instruction.followUpEnvVariant,
                hasClip = catalog::hasPrompt
            )
        }
        return listOfNotNull(lead, follow)
    }

    /** Clip ids and priority for any event, or null when it is not spoken. */
    fun clipsFor(event: NavEvent): Pair<List<String>, Int>? = when (event) {
        is NavEvent.Instruction -> clipsFor(event).takeIf { it.isNotEmpty() }?.let { it to event.priority }
        is NavEvent.CameraWarning -> {
            val limit = event.camera.speedLimitKmh.toInt()
            val id = if (limit > 0 && catalog.hasPrompt("camera_speed_$limit")) "camera_speed_$limit" else "camera_ahead"
            listOf(id) to 1
        }
        is NavEvent.SpeedLimitExceeded -> listOf("speed_warning") to 1
        is NavEvent.RerouteTriggered -> listOf("rerouting") to 3
        is NavEvent.RerouteSuccess -> listOf("route_updated") to 3
        is NavEvent.Arrival -> listOf("arrived_successfully") to 0
        else -> null
    }

    fun handleEvent(event: NavEvent) {
        val (ids, priority) = clipsFor(event) ?: return
        play(ids, priority)
    }

    /** Kept for callers of 0.1: speaks one instruction. */
    fun handleInstruction(instruction: NavEvent.Instruction) = handleEvent(instruction)

    fun playPrompt(id: String) = play(listOf(id), 2)

    @Synchronized
    fun play(ids: List<String>, priority: Int) {
        if (isMuted) return
        val paths = ids.mapNotNull { catalog.assetPath(it) }
        if (paths.isEmpty()) return
        if (mediaPlayer?.isPlaying == true && priority > playingPriority) return
        stopPlayer()
        playingPriority = priority
        playFrom(paths, 0, ++generation)
    }

    private fun playFrom(paths: List<String>, index: Int, gen: Int) {
        if (gen != generation) return
        if (index >= paths.size) {
            playingPriority = Int.MAX_VALUE
            return
        }
        try {
            val afd = context.assets.openFd(paths[index])
            mediaPlayer = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                afd.close()
                setOnCompletionListener {
                    it.release()
                    synchronized(this@NavVoiceEngine) {
                        if (mediaPlayer === it) mediaPlayer = null
                        playFrom(paths, index + 1, gen)
                    }
                }
                prepare()
                start()
            }
        } catch (_: Exception) {
            playFrom(paths, index + 1, gen)
        }
    }

    private fun stopPlayer() {
        try {
            mediaPlayer?.stop()
            mediaPlayer?.release()
        } catch (_: Exception) {
        }
        mediaPlayer = null
    }

    @Synchronized
    fun stop() {
        generation++
        playingPriority = Int.MAX_VALUE
        stopPlayer()
    }
}
