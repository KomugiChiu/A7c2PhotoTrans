package tw.komugi.alphawifi

import android.app.Activity
import android.hardware.usb.UsbConstants.*
import kotlinx.coroutines.*

internal suspend fun Activity.withPcRemote(use: suspend (SonyPc) -> Unit) =
    withSonyUsb { device, connection ->
        check(device.productId == 0x0e8c) { "請在 α7C II 切換至 USB「PC 遙控」後重新接線" }
        val usb = (0 until device.interfaceCount).map(device::getInterface).firstOrNull {
            it.interfaceClass == USB_CLASS_STILL_IMAGE
        } ?: error("找不到相機 PTP 介面")
        val endpoints = (0 until usb.endpointCount).map(usb::getEndpoint)
        fun bulk(direction: Int) = endpoints.first { it.type == USB_ENDPOINT_XFER_BULK && it.direction == direction }
        val input = bulk(USB_DIR_IN)
        val output = bulk(USB_DIR_OUT)
        val camera = SonyPc(UsbPtp(
            write = { data ->
                check(connection.bulkTransfer(output, data, data.size, 3000) == data.size) { "USB 寫入失敗" }
            },
            read = { data, length -> connection.bulkTransfer(input, data, length, 3000) }
        ))
        check(connection.claimInterface(usb, false)) { "USB 正由其他程式使用" }
        try {
            withContext(Dispatchers.IO) { camera.open() }
            use(camera)
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                camera.close()
                connection.releaseInterface(usb)
            }
        }
    }
