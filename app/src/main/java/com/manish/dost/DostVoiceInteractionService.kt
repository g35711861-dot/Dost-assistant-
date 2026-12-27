package com.manish.dost

import android.content.Intent
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession

/** Default-assistant entry point: appears in Settings > Default apps >
 *  Digital assistant app, so Manish can select दोस्त there. Assist
 *  gesture / power-button long-press then starts listening directly —
 *  no opening the app, no tapping the mic. */
class DostVoiceInteractionService : VoiceInteractionService() {
    override fun onReady() {
        super.onReady()
        // Keep the always-listening foreground service alive too.
        try {
            startForegroundService(Intent(this, AssistantService::class.java))
        } catch (e: Exception) {}
    }
}

class DostVoiceSessionService :
    android.service.voice.VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession {
        return DostVoiceSession(this)
    }
}

class DostVoiceSession(context: android.content.Context) :
    VoiceInteractionSession(context) {
    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        // Assist invoked (gesture/power button/screen locked): wake दोस्त
        // straight into conversation mode and listen for the command.
        try {
            val intent = Intent(context, AssistantService::class.java)
                .setAction(AssistantService.ACTION_WAKE)
            context.startForegroundService(intent)
        } catch (e: Exception) {}
        hide()
    }
}

/** Recognition service required for default-assistant eligibility.
 *  Actual hearing is done by AssistantService (Vosk wake + Google hi-IN). */
class DostRecognitionService : android.speech.RecognitionService() {
    override fun onStartListening(
        recognizerIntent: Intent?, listener: Callback?
    ) {
        try {
            val intent = Intent(this, AssistantService::class.java)
                .setAction(AssistantService.ACTION_WAKE)
            startForegroundService(intent)
        } catch (e: Exception) {}
        try {
            listener?.error(android.speech.SpeechRecognizer.ERROR_CLIENT)
        } catch (e: Exception) {}
    }
    override fun onCancel(listener: Callback?) {}
    override fun onStopListening(listener: Callback?) {}
}
