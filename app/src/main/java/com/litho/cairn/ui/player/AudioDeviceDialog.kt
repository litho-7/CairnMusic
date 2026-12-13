package com.litho.cairn.ui.player

import com.litho.cairn.theme.CairnAlertDialogBuilder

import android.content.Context
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRouter
import android.os.Build
import android.provider.Settings
import android.view.LayoutInflater
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.litho.cairn.R
import com.litho.cairn.databinding.DialogAudioDeviceBinding
import kotlin.math.roundToInt

/**
 * MD2 dialog for inspecting output audio devices, adjusting media volume,
 * and jumping to system audio output / Bluetooth switcher.
 */
object AudioDeviceDialog {

    fun show(context: Context) {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val binding = DialogAudioDeviceBinding.inflate(LayoutInflater.from(context))

        val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val currentVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).coerceIn(0, maxVol)
        binding.sliderMediaVolume.valueFrom = 0f
        binding.sliderMediaVolume.valueTo = maxVol.toFloat()
        binding.sliderMediaVolume.value = currentVol.toFloat()
        updatePercentLabel(binding, currentVol, maxVol)

        binding.sliderMediaVolume.addOnChangeListener { _, value, fromUser ->
            val target = value.roundToInt().coerceIn(0, maxVol)
            if (fromUser) {
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
            }
            updatePercentLabel(binding, target, maxVol)
        }

        binding.textAudioDevices.text = buildDeviceSummary(context, audioManager)

        val dialog = CairnAlertDialogBuilder(context)
            .setTitle(R.string.title_audio_device)
            .setView(binding.root)
            .setPositiveButton(R.string.action_confirm, null)
            .create()

        binding.btnOpenSystemOutput.setOnClickListener {
            dialog.dismiss()
            openSystemAudioPanel(context)
        }

        dialog.show()
    }

    private fun updatePercentLabel(binding: DialogAudioDeviceBinding, volume: Int, maxVolume: Int) {
        val pct = ((volume * 100f) / maxVolume).roundToInt().coerceIn(0, 100)
        binding.textVolumePercent.text = "$pct%"
    }

    private fun buildDeviceSummary(context: Context, audioManager: AudioManager): String {
        val activeRouteName = runCatching {
            val router = context.getSystemService(Context.MEDIA_ROUTER_SERVICE) as? MediaRouter
            router?.getSelectedRoute(MediaRouter.ROUTE_TYPE_LIVE_AUDIO)?.getName(context)?.toString()
        }.getOrNull()?.takeIf { it.isNotBlank() }

        val devices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .filter { isUserVisibleOutput(it.type) }

        val lines = ArrayList<String>()
        if (activeRouteName != null) {
            lines.add("当前路由：$activeRouteName")
        }
        val seenLabels = LinkedHashSet<String>()
        for (dev in devices) {
            val kind = formatDeviceType(dev.type)
            val name = dev.productName?.toString()?.trim().orEmpty()
            val label = if (name.isNotEmpty() && !name.equals(kind, ignoreCase = true)) {
                "$kind（$name）"
            } else {
                kind
            }
            if (seenLabels.add(label)) {
                lines.add("• $label")
            }
        }
        if (lines.isEmpty()) {
            lines.add("• 本机扬声器")
        }
        return lines.joinToString("\n")
    }

    private fun isUserVisibleOutput(type: Int): Boolean {
        return when (type) {
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_HDMI,
            AudioDeviceInfo.TYPE_LINE_ANALOG,
            AudioDeviceInfo.TYPE_LINE_DIGITAL -> true
            else -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                (type == AudioDeviceInfo.TYPE_BLE_HEADSET || type == AudioDeviceInfo.TYPE_BLE_SPEAKER)
        }
    }

    private fun formatDeviceType(type: Int): String {
        return when (type) {
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "本机扬声器"
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "有线耳机"
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "蓝牙音频"
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_USB_HEADSET -> "USB 音频"
            AudioDeviceInfo.TYPE_HDMI -> "HDMI 输出"
            AudioDeviceInfo.TYPE_LINE_ANALOG,
            AudioDeviceInfo.TYPE_LINE_DIGITAL -> "线路输出"
            else -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                (type == AudioDeviceInfo.TYPE_BLE_HEADSET || type == AudioDeviceInfo.TYPE_BLE_SPEAKER)
            ) {
                "LE Audio 蓝牙设备"
            } else {
                "音频输出设备"
            }
        }
    }

    private fun openSystemAudioPanel(context: Context) {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Intent(Settings.Panel.ACTION_VOLUME)
        } else {
            Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
        }
        runCatching { context.startActivity(intent) }.onFailure {
            runCatching { context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
        }
    }
}
