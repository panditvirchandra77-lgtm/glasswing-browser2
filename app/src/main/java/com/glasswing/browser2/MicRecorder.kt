package com.glasswing.browser2

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import android.os.Environment
import java.io.File

/**
 * Light-path mic capture: record to a local file and hand the path back to the
 * agent for transcription. Kept deliberately simple (no live streaming codec)
 * to match the "choose the light path" note in the spec.
 */
object MicRecorder {
    private var recorder: MediaRecorder? = null
    private var outFile: File? = null

    @Suppress("DEPRECATION")
    fun start(ctx: Context) {
        if (recorder != null) return
        val f = File(ctx.getExternalFilesDir(Environment.DIRECTORY_MUSIC), "gw_mic_${System.currentTimeMillis()}.m4a")
        outFile = f
        recorder = (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            MediaRecorder(ctx) else MediaRecorder()).apply {
            setAudioSource(MediaRecorder.AudioSource.MIC)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            setOutputFile(f.absolutePath)
            prepare()
            start()
        }
    }

    fun stop(): String {
        val f = outFile
        try {
            recorder?.stop(); recorder?.release()
        } catch (e: Exception) { }
        recorder = null
        outFile = null
        return f?.absolutePath ?: "no-file"
    }
}
