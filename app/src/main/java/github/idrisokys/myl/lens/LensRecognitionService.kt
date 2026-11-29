package github.idrisokys.myl.lens

import android.content.Intent
import android.speech.RecognitionService

/** Boş konuşma tanıma servisi: yalnızca Android'in asistan listesinde MyL'nin görünebilmesi için gerekir. */
class LensRecognitionService : RecognitionService() {
    override fun onStartListening(recognizerIntent: Intent?, listener: Callback?) {}
    override fun onCancel(listener: Callback?) {}
    override fun onStopListening(listener: Callback?) {}
}
