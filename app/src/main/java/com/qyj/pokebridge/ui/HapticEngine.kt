package com.qyj.pokebridge.ui

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

class HapticEngine(context: Context) {

    private val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val mgr = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
        mgr?.defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }

    fun onKeyDown() {
        val v = vibrator ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            v.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_CLICK)
        ) {
            val effect = VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.85f)
                .compose()
            v.vibrate(effect)
        } else {
            v.vibrate(VibrationEffect.createOneShot(18L, 170))
        }
    }

    fun onChargeTick() {
        val v = vibrator ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            v.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_TICK)
        ) {
            val effect = VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.45f)
                .compose()
            v.vibrate(effect)
        } else {
            v.vibrate(VibrationEffect.createOneShot(10L, 90))
        }
    }

    fun onForceTriggered() {
        val v = vibrator ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            v.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_THUD)
        ) {
            val effect = VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_THUD, 1.0f)
                .compose()
            v.vibrate(effect)
        } else {
            v.vibrate(VibrationEffect.createOneShot(36L, 255))
        }
    }

    fun onSuccess() {
        val v = vibrator ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            v.areAllPrimitivesSupported(
                VibrationEffect.Composition.PRIMITIVE_CLICK,
                VibrationEffect.Composition.PRIMITIVE_QUICK_RISE
            )
        ) {
            val effect = VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.8f)
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_QUICK_RISE, 0.9f, 55)
                .compose()
            v.vibrate(effect)
        } else {
            v.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 18, 55, 28), -1))
        }
    }

    fun onWarning() {
        val v = vibrator ?: return
        v.vibrate(VibrationEffect.createOneShot(25L, 110))
    }

    fun onSafetyBlocked() {
        val v = vibrator ?: return
        v.vibrate(
            VibrationEffect.createWaveform(
                longArrayOf(0, 12, 32, 14),
                intArrayOf(0, 190, 0, 130),
                -1
            )
        )
    }

    fun onArmedLatch() {
        val v = vibrator ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            v.areAllPrimitivesSupported(
                VibrationEffect.Composition.PRIMITIVE_THUD,
                VibrationEffect.Composition.PRIMITIVE_CLICK
            )
        ) {
            val effect = VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_THUD, 0.9f)
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 1.0f, 45)
                .compose()
            v.vibrate(effect)
        } else {
            v.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 28, 35, 16), -1))
        }
    }

    fun onError() {
        val v = vibrator ?: return
        v.vibrate(
            VibrationEffect.createWaveform(
                longArrayOf(0, 22, 45, 22, 45, 30),
                intArrayOf(0, 200, 0, 200, 0, 240),
                -1
            )
        )
    }
}
