package com.radhe.assistant.tools

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.view.KeyEvent
import com.radhe.assistant.core.PromptFence
import com.radhe.assistant.service.MusicListenerService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Phone ke music app (khaaskar Lark Player) ka control.
 *
 * Do raaste hain:
 * 1) Anumati mili ho (notification access) toh asal media
 *    session milta hai — gaane ka naam/gayak padh sakte
 *    hain aur play/pause/next/previous seedha usi app ko
 *    jata hai. Lark Player chal raha ho toh pehle wahi.
 * 2) Anumati na ho toh bhi play/pause/next/previous media-
 *    button raaste se chalte hain (jo app aakhri me baja,
 *    usi ko), sirf gaane ka naam nahi milta. Tab Jenna
 *    apni boli me anumati maangti hai, raw English nahi.
 */
class MusicControlTool(private val context: Context) : Tool {
    override val name = "music_control"
    override val description =
        "Phone ke music app (Lark Player aadi) ko control karo. " +
            "action: now_playing (chal raha gaana batao), play, " +
            "pause, toggle, next, previous, open_lark " +
            "(Lark Player kholo), request_permission " +
            "(gaane ka naam padhne ki anumati wali screen kholo)."
    override val parametersJson =
        """{"type":"object","properties":{""" +
            """"action":{"type":"string","enum":["now_playing",""" +
            """"play","pause","toggle","next","previous",""" +
            """"open_lark","request_permission"]}},""" +
            """"required":["action"]}"""
    override val needsApproval = true

    // Ek baar haan mil jaye toh is session me dobara dabba
    // nahi — gaana badalna roz ka chhota kaam hai.
    override val rememberApproval = true

    override fun approvalSummary(argsJson: String): String =
        when (actionOf(argsJson)) {
            "now_playing" -> "Chal raha gaana dekhna hai"
            "play" -> "Gaana chalana hai"
            "pause" -> "Gaana rokna hai"
            "toggle" -> "Gaana chalana/rokna hai"
            "next" -> "Agla gaana lagana hai"
            "previous" -> "Pichhla gaana lagana hai"
            "open_lark" -> "Lark Player kholna hai"
            "request_permission" ->
                "Music anumati wali Settings screen kholni hai"
            else -> "Music control chalana hai"
        }

    private fun actionOf(argsJson: String): String =
        ToolArgs.string(ToolArgs.parse(argsJson), "action")
            .trim().lowercase()

    override suspend fun run(argsJson: String): String =
        withContext(Dispatchers.Main) {
            when (val action = actionOf(argsJson)) {
                "now_playing" -> nowPlaying()
                "play", "pause", "toggle", "next", "previous" ->
                    control(action)
                "open_lark" -> openLark()
                "request_permission" -> requestPermission()
                else -> "Music ka yeh kaam samajh nahi aaya: " +
                    PromptFence.strip(action).take(40)
            }
        }

    /** Anumati ho toh asal session, warna khaali suchi. */
    private fun sessions(): List<MediaController> {
        if (!MusicListenerService.isEnabled(context)) {
            return emptyList()
        }
        return try {
            val manager = context.getSystemService(
                Context.MEDIA_SESSION_SERVICE
            ) as? MediaSessionManager ?: return emptyList()
            manager.getActiveSessions(
                MusicListenerService.component(context)
            ).orEmpty()
        } catch (ignored: Throwable) {
            emptyList()
        }
    }

    /**
     * Kaun sa app control ho: Lark Player pehle, fir jo
     * baj raha hai, fir jo aakhri me baja.
     */
    private fun pick(list: List<MediaController>): MediaController? =
        list.firstOrNull { it.packageName == LARK_PACKAGE }
            ?: list.firstOrNull {
                it.playbackState?.state == PlaybackState.STATE_PLAYING
            }
            ?: list.firstOrNull()

    private fun appLabel(packageName: String): String {
        if (packageName == LARK_PACKAGE) return "Lark Player"
        return try {
            val info = context.packageManager
                .getApplicationInfo(packageName, 0)
            context.packageManager.getApplicationLabel(info)
                .toString()
        } catch (ignored: Throwable) {
            packageName
        }
    }

    private fun describe(controller: MediaController): String {
        val meta = try {
            controller.metadata
        } catch (ignored: Throwable) {
            null
        }
        val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE)
            ?.trim().orEmpty()
        val artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?.trim().orEmpty()
            .ifBlank {
                meta?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
                    ?.trim().orEmpty()
            }
        val playing =
            controller.playbackState?.state == PlaybackState.STATE_PLAYING
        val app = appLabel(controller.packageName)
        val song = when {
            title.isNotBlank() && artist.isNotBlank() ->
                "\"$title\" — $artist"
            title.isNotBlank() -> "\"$title\""
            else -> "gaane ka naam app ne nahi diya"
        }
        return (if (playing) "Abhi baj raha hai: " else "Ruka hua hai: ") +
            PromptFence.strip(song).take(200) +
            " ($app me)"
    }

    private fun permissionHint(): String =
        "Gaane ka naam padhne ke liye mujhe ek anumati " +
            "chahiye 🥺 Phone ki Settings me jaakar Jenna ko " +
            "notification padhne ki anumati de do, fir main " +
            "chal raha gaana bata bhi dungi aur badal bhi " +
            "dungi. Bina anumati ke bhi play, pause, agla " +
            "aur pichhla gaana main kar sakti hu. " +
            "Anumati wali screen kholne ko bolo toh khol dungi."

    private fun nowPlaying(): String {
        if (!MusicListenerService.isEnabled(context)) {
            return permissionHint()
        }
        val controller = pick(sessions())
            ?: return "Abhi koi gaana nahi baj raha. " +
                "Lark Player kholne ko bolo toh khol dungi 😊"
        return describe(controller)
    }

    private suspend fun control(action: String): String {
        val controller = pick(sessions())
        if (controller != null) {
            try {
                val controls = controller.transportControls
                when (action) {
                    "play" -> controls.play()
                    "pause" -> controls.pause()
                    "toggle" ->
                        if (controller.playbackState?.state ==
                            PlaybackState.STATE_PLAYING
                        ) {
                            controls.pause()
                        } else {
                            controls.play()
                        }
                    "next" -> controls.skipToNext()
                    "previous" -> controls.skipToPrevious()
                }
                // App ko haalat badalne ka pal do, fir asal
                // haalat batao — andaaz wala "ho gaya" nahi.
                delay(600)
                return describe(controller)
            } catch (ignored: Throwable) {
                // Session mar gaya ho toh media-button raasta.
            }
        }
        return mediaButton(action)
    }

    /**
     * Bina anumati wala raasta: media button ka sanket
     * aakhri baje app ko jata hai. Naam nahi milta, isliye
     * natije me woh saaf likha hai.
     */
    private fun mediaButton(action: String): String {
        val keyCode = when (action) {
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "toggle" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            else -> return "Music ka yeh kaam samajh nahi aaya."
        }
        return try {
            val audio = context.getSystemService(
                Context.AUDIO_SERVICE
            ) as? AudioManager
                ?: return "Phone par music control nahi chala."
            audio.dispatchMediaKeyEvent(
                KeyEvent(KeyEvent.ACTION_DOWN, keyCode)
            )
            audio.dispatchMediaKeyEvent(
                KeyEvent(KeyEvent.ACTION_UP, keyCode)
            )
            val done = when (action) {
                "play" -> "Gaana chala diya 🎵"
                "pause" -> "Gaana rok diya."
                "toggle" -> "Gaana chala/rok diya."
                "next" -> "Agla gaana laga diya 🎵"
                else -> "Pichhla gaana laga diya 🎵"
            }
            if (MusicListenerService.isEnabled(context)) {
                done
            } else {
                done + " Gaane ka naam jaanna ho toh mujhe " +
                    "notification wali anumati de do, fir " +
                    "naam bhi bata dungi."
            }
        } catch (ignored: Throwable) {
            "Phone par music control nahi chala. Lark Player " +
                "khol kar ek baar gaana chala do, fir main " +
                "sambhal lungi."
        }
    }

    private fun openLark(): String {
        val launch = try {
            context.packageManager
                .getLaunchIntentForPackage(LARK_PACKAGE)
        } catch (ignored: Throwable) {
            null
        } ?: return "Lark Player phone par nahi mila. " +
            "Woh laga ho toh ek baar khol kar gaana chala do."
        return try {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(launch)
            "Lark Player khol diya 🎵"
        } catch (ignored: Throwable) {
            "Lark Player nahi khula. Phone se ek baar khol do."
        }
    }

    private fun requestPermission(): String {
        if (MusicListenerService.isEnabled(context)) {
            return "Anumati pehle se mili hui hai 😊 " +
                "Chal raha gaana poochho, bata dungi."
        }
        return if (MusicListenerService.openSettings(context)) {
            "Anumati wali screen khol di hai. Wahan Jenna " +
                "ko chalu kar do, fir main chal raha gaana " +
                "bata bhi dungi aur badal bhi dungi 🎵"
        } else {
            permissionHint()
        }
    }

    private companion object {
        const val LARK_PACKAGE = "com.dywx.larkplayer"
    }
}
