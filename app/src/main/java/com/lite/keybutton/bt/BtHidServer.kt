/*
 * 作者：sky言午
 */

package com.lite.keybutton.bt

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import android.util.Log
import java.util.UUID

/**
 * 本机作为 BLE HID 外设（HID over GATT Profile, HOGP）。
 *
 * 这是普通应用（无需 root / 系统签名）唯一可行的「手机当蓝牙键盘鼠标」路径：
 * 自建 GATT Server，广播 HID 服务 0x1812，主机（Windows / macOS / Linux）连上后
 * 订阅 Report 特征即可收到键鼠报告，对端无需安装任何软件。
 *
 * 为什么不用 BluetoothHidDevice：
 *   它是 @SystemApi，调用链要求 BLUETOOTH_PRIVILEGED（platform 签名），
 *   普通应用即使拿到 Shizuku（shell uid）也拿不到该权限，只能走 BLE GATT。
 */
class BtHidServer(private val context: Context) {

    companion object {
        private const val TAG = "BtHidServer"

        val HID_SERVICE: UUID = uuid16(0x1812)
        private val GAP_SERVICE = uuid16(0x1800)
        private val CHAR_DEVICE_NAME = uuid16(0x2A00)
        private val CHAR_APPEARANCE = uuid16(0x2A01)
        private val CHAR_HID_INFO = uuid16(0x2A4A)
        private val CHAR_REPORT_MAP = uuid16(0x2A4B)
        private val CHAR_HID_CONTROL = uuid16(0x2A4C)
        private val CHAR_REPORT = uuid16(0x2A4D)
        private val CHAR_PROTOCOL_MODE = uuid16(0x2A4E)
        private val DESC_CCCD = uuid16(0x2902)
        private val DESC_REPORT_REF = uuid16(0x2908)

        /** 广播名：主机蓝牙列表里看到的名字 */
        const val DEVICE_NAME = "键盘 蓝牙键鼠"
        /** 设备外观：0x03C1 = Keyboard，让主机自动按键盘驱动加载 */
        private const val APPEARANCE_KEYBOARD = 0x03C1

        private const val REPORT_ID_KEYBOARD = 1
        private const val REPORT_ID_MOUSE = 2

        // ---------------- HID 报告描述符 ----------------
        // 键盘（Report ID 1，8 字节）：修饰键 / 保留 / 6 个按键 usage
        private val KEYBOARD_REPORT_MAP: ByteArray = intArrayOf(
            0x05, 0x01,                    // Usage Page (Generic Desktop)
            0x09, 0x06,                    // Usage (Keyboard)
            0xA1, 0x01,           // Collection (Application)
            0x85, 0x01,           //   Report ID (1)
            0x05, 0x07,                    //   Usage Page (Keyboard)
            0x19, 0xE0,           //   Usage Min (0xE0)
            0x29, 0xE7,           //   Usage Max (0xE7)
            0x15, 0x00,                    //   Logical Min 0
            0x25, 0x01,                    //   Logical Max 1
            0x75, 0x01,                    //   Report Size 1
            0x95, 0x08,                    //   Report Count 8
            0x81, 0x02,                    //   Input (Data,Var,Abs) 修饰键位
            0x95, 0x01,                    //   Report Count 1
            0x75, 0x08,                    //   Report Size 8
            0x81, 0x01,                    //   Input (Const) 保留字节
            0x95, 0x06,                    //   Report Count 6
            0x75, 0x08,                    //   Report Size 8
            0x15, 0x00,                    //   Logical Min 0
            0x25, 0x65,                    //   Logical Max 101
            0x05, 0x07,                    //   Usage Page (Keyboard)
            0x19, 0x00,                    //   Usage Min 0
            0x29, 0x65,                    //   Usage Max 101
            0x81, 0x00,                    //   Input (Data,Array) 6 键同按
            0xC0,                 // End Collection
        ).map { it.toByte() }.toByteArray()

        // 鼠标（Report ID 2，4 字节）：按键位 / X / Y / 滚轮
        private val MOUSE_REPORT_MAP: ByteArray = intArrayOf(
            0x05, 0x01,                    // Usage Page (Generic Desktop)
            0x09, 0x02,                    // Usage (Mouse)
            0xA1, 0x01,           // Collection (Application)
            0x85, 0x02,           //   Report ID (2)
            0x09, 0x01,                    //   Usage (Pointer)
            0xA1, 0x00,           //   Collection (Physical)
            0x05, 0x09,                    //     Usage Page (Button)
            0x19, 0x01,                    //     Usage Min 1
            0x29, 0x03,                    //     Usage Max 3
            0x15, 0x00,                    //     Logical Min 0
            0x25, 0x01,                    //     Logical Max 1
            0x95, 0x03,                    //     Report Count 3
            0x75, 0x01,                    //     Report Size 1
            0x81, 0x02,                    //     Input (Data,Var,Abs) 左右中
            0x95, 0x01,                    //     Report Count 1
            0x75, 0x05,                    //     Report Size 5
            0x81, 0x03,                    //     Input (Const,Var,Abs) 补位
            0x05, 0x01,                    //     Usage Page (Generic Desktop)
            0x09, 0x30,                    //     Usage X
            0x09, 0x31,                    //     Usage Y
            0x09, 0x38,                    //     Usage Wheel
            0x15, 0x81,           //     Logical Min -127
            0x25, 0x7F,                    //     Logical Max 127
            0x75, 0x08,                    //     Report Size 8
            0x95, 0x03,                    //     Report Count 3
            0x81, 0x06,                    //     Input (Data,Var,Rel)
            0xC0,                 //   End Collection
            0xC0,                 // End Collection
        ).map { it.toByte() }.toByteArray()

        fun uuid16(short: Int): UUID =
            UUID.fromString(String.format("%08x-0000-1000-8000-00805f9b34fb", short))
    }

    private val manager: BluetoothManager? =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val adapter: BluetoothAdapter? = manager?.adapter

    private var server: BluetoothGattServer? = null
    private var kbReport: BluetoothGattCharacteristic? = null
    private var mouseReport: BluetoothGattCharacteristic? = null

    /** 当前订阅（连接）到本机的主机 */
    @Volatile
    var connectedDevice: BluetoothDevice? = null
        private set

    @Volatile private var kbNotifyOn = false
    @Volatile private var mouseNotifyOn = false

    /** 启动前的本机蓝牙名，关闭时还原，避免永久改掉用户设备名 */
    private val originalName: String? = try {
        adapter?.name
    } catch (_: Throwable) {
        null
    }

    /** 状态回调（字符串，直接用于 UI 展示） */
    var onStatus: ((String) -> Unit)? = null

    val isConnected: Boolean get() = connectedDevice != null

    @Volatile
    var currentStatus: String = "蓝牙模式未启动"
        private set

    private fun status(text: String) {
        currentStatus = text
        try {
            onStatus?.invoke(text)
        } catch (_: Throwable) {
        }
    }

    // ------------------------------------------------------------ 启停

    fun start(): Boolean {
        val a = adapter ?: run {
            status("本机没有蓝牙适配器")
            return false
        }
        val mgr = manager ?: run {
            status("蓝牙服务不可用")
            return false
        }

        try {
            if (!a.isEnabled) {
                status("蓝牙未开启，请先在系统设置里打开蓝牙")
                return false
            }
        } catch (t: Throwable) {
            status("读取蓝牙状态失败：${t.javaClass.simpleName}")
            return false
        }

        val advAvailable = try {
            a.bluetoothLeAdvertiser != null
        } catch (t: Throwable) {
            status("检测 BLE 广播能力失败（可能缺少蓝牙权限）：${t.javaClass.simpleName}")
            false
        }
        if (!advAvailable) {
            status("本机不支持 BLE 外设广播，无法作为蓝牙键鼠")
            return false
        }

        // 广播名：主机列表里显示为「键盘 蓝牙键鼠」
        try {
            if (a.name != DEVICE_NAME) a.name = DEVICE_NAME
        } catch (_: Throwable) {
        }

        if (server == null) {
            val opened = try {
                mgr.openGattServer(context, callback)
            } catch (t: Throwable) {
                status("打开 GATT 服务失败：${t.javaClass.simpleName}")
                null
            }
            server = opened ?: return false
        }
        try {
            server?.clearServices()
        } catch (_: Throwable) {
        }

        val okHid = try {
            server?.addService(buildHidService()) ?: false
        } catch (t: Throwable) {
            Log.w(TAG, "add HID service 失败: ${t.javaClass.simpleName}")
            status("注册 HID 服务异常：${t.javaClass.simpleName}")
            false
        }
        try {
            server?.addService(buildGapService())
        } catch (_: Throwable) {
        }

        if (!okHid) {
            status("注册 HID 服务失败（系统可能限制 BLE 外设）")
            stop()
            return false
        }

        startAdvertising()
        status("正在广播，等待主机连接")
        return true
    }

    private fun startAdvertising() {
        val adv = try {
            adapter?.bluetoothLeAdvertiser
        } catch (_: Throwable) {
            null
        } ?: run {
            status("BLE 广播不可用")
            return
        }

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(2) // TX_POWER_MEDIUM
            .setConnectable(true)
            .setTimeout(0)
            .build()
        val data = AdvertiseData.Builder()
            .addServiceUuid(ParcelUuid(HID_SERVICE))
            .setIncludeTxPowerLevel(false)
            .build()
        val scanResponse = AdvertiseData.Builder()
            .setIncludeDeviceName(true)
            .build()

        try {
            adv.stopAdvertising(advCallback)
        } catch (_: Throwable) {
        }
        try {
            adv.startAdvertising(settings, data, scanResponse, advCallback)
        } catch (t: Throwable) {
            status("启动广播失败：${t.javaClass.simpleName}")
        }
    }

    fun stop() {
        try {
            adapter?.bluetoothLeAdvertiser?.stopAdvertising(advCallback)
        } catch (_: Throwable) {
        }
        try {
            server?.clearServices()
        } catch (_: Throwable) {
        }
        try {
            server?.close()
        } catch (_: Throwable) {
        }
        server = null
        kbReport = null
        mouseReport = null
        connectedDevice = null
        kbNotifyOn = false
        mouseNotifyOn = false

        try {
            val orig = originalName
            val a = adapter
            if (orig != null && a != null && a.name != orig) a.name = orig
        } catch (_: Throwable) {
        }
        status("蓝牙模式已关闭")
    }

    private val advCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            status("正在广播，等待主机连接")
        }

        override fun onStartFailure(errorCode: Int) {
            val why = when (errorCode) {
                ADVERTISE_FAILED_DATA_TOO_LARGE -> "广播数据超长"
                ADVERTISE_FAILED_TOO_MANY_ADVERTISERS -> "广播数量已达上限"
                ADVERTISE_FAILED_ALREADY_STARTED -> "广播已在运行"
                ADVERTISE_FAILED_INTERNAL_ERROR -> "系统内部错误"
                ADVERTISE_FAILED_FEATURE_UNSUPPORTED -> "本机不支持 BLE 广播"
                else -> "错误码 $errorCode"
            }
            status("广播失败：$why")
        }
    }

    // ------------------------------------------------------------ GATT 服务

    private fun buildHidService(): BluetoothGattService {
        val service = BluetoothGattService(HID_SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)

        // HID Information：bcdHID=0x0111 / country=0 / flags=0x02(可连接)
        service.addCharacteristic(
            BluetoothGattCharacteristic(
                CHAR_HID_INFO,
                BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_READ
            ).apply {
                value = byteArrayOf(0x11, 0x01, 0x00, 0x02)
            }
        )

        // Report Map：键盘 + 鼠标复合描述符
        service.addCharacteristic(
            BluetoothGattCharacteristic(
                CHAR_REPORT_MAP,
                BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_READ
            ).apply {
                value = KEYBOARD_REPORT_MAP + MOUSE_REPORT_MAP
            }
        )

        // HID Control Point（Suspend / Exit Suspend），主机可能写入，收到即应答
        service.addCharacteristic(
            BluetoothGattCharacteristic(
                CHAR_HID_CONTROL,
                BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE
            )
        )

        // Protocol Mode：0x01 = Report Protocol（默认）
        service.addCharacteristic(
            BluetoothGattCharacteristic(
                CHAR_PROTOCOL_MODE,
                BluetoothGattCharacteristic.PROPERTY_READ or
                    BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_READ or
                    BluetoothGattCharacteristic.PERMISSION_WRITE
            ).apply {
                value = byteArrayOf(0x01)
            }
        )

        val kb = makeReport(REPORT_ID_KEYBOARD, ByteArray(8))
        val mouse = makeReport(REPORT_ID_MOUSE, ByteArray(4))
        kbReport = kb
        mouseReport = mouse
        service.addCharacteristic(kb)
        service.addCharacteristic(mouse)

        return service
    }

    private fun makeReport(reportId: Int, initial: ByteArray): BluetoothGattCharacteristic {
        val c = BluetoothGattCharacteristic(
            CHAR_REPORT,
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ
        )
        @Suppress("DEPRECATION")
        c.value = initial

        // Report Reference：告诉主机这个 Report 属于哪个 Report ID / 输入类型
        val ref = BluetoothGattDescriptor(
            DESC_REPORT_REF,
            BluetoothGattDescriptor.PERMISSION_READ
        )
        @Suppress("DEPRECATION")
        ref.value = byteArrayOf(reportId.toByte(), 0x01)
        c.addDescriptor(ref)

        // CCCD：主机写 0x0001 表示开启 notify
        val cccd = BluetoothGattDescriptor(
            DESC_CCCD,
            BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
        )
        @Suppress("DEPRECATION")
        cccd.value = byteArrayOf(0x00, 0x00)
        c.addDescriptor(cccd)

        return c
    }

    private fun buildGapService(): BluetoothGattService {
        val service = BluetoothGattService(GAP_SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        try {
            val name = BluetoothGattCharacteristic(
                CHAR_DEVICE_NAME,
                BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_READ
            )
            @Suppress("DEPRECATION")
            name.value = DEVICE_NAME.toByteArray(Charsets.UTF_8)
            service.addCharacteristic(name)

            val appearance = BluetoothGattCharacteristic(
                CHAR_APPEARANCE,
                BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_READ
            )
            @Suppress("DEPRECATION")
            appearance.value = byteArrayOf(
                (APPEARANCE_KEYBOARD and 0xFF).toByte(),
                ((APPEARANCE_KEYBOARD shr 8) and 0xFF).toByte()
            )
            service.addCharacteristic(appearance)
        } catch (_: Throwable) {
        }
        return service
    }

    // ------------------------------------------------------------ 发送报告

    /** 键盘报告：modifiers + reserved + 6 个 usage */
    fun sendKeyboard(report: ByteArray): Boolean {
        val dev = connectedDevice ?: return false
        if (!kbNotifyOn) return false
        val ch = kbReport ?: return false
        return notify(dev, ch, report)
    }

    /** 鼠标报告：buttons + dx + dy + wheel */
    fun sendMouse(report: ByteArray): Boolean {
        val dev = connectedDevice ?: return false
        if (!mouseNotifyOn) return false
        val ch = mouseReport ?: return false
        return notify(dev, ch, report)
    }

    private fun notify(
        dev: BluetoothDevice,
        ch: BluetoothGattCharacteristic,
        value: ByteArray
    ): Boolean {
        val s = server ?: return false
        return try {
            val ok: Boolean
            if (Build.VERSION.SDK_INT >= 33) {
                @Suppress("DEPRECATION")
                ch.value = value
                ok = s.notifyCharacteristicChanged(dev, ch, false, value) == 0 // 0 = SUCCESS
            } else {
                @Suppress("DEPRECATION")
                ch.value = value
                @Suppress("DEPRECATION")
                ok = s.notifyCharacteristicChanged(dev, ch, false)
            }
            ok
        } catch (t: Throwable) {
            Log.w(TAG, "notify 失败: ${t.javaClass.simpleName}")
            false
        }
    }

    // ------------------------------------------------------------ 回调

    private val callback = object : BluetoothGattServerCallback() {

        override fun onServiceAdded(status: Int, service: BluetoothGattService?) {
            Log.i(TAG, "service added: ${service?.uuid} status=$status")
        }

        override fun onConnectionStateChange(
            device: BluetoothDevice?,
            status: Int,
            newState: Int
        ) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    connectedDevice = device
                    this@BtHidServer.status("主机已连接：${safeName(device)}，等待订阅…")
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    if (connectedDevice?.address == device?.address) {
                        connectedDevice = null
                        kbNotifyOn = false
                        mouseNotifyOn = false
                        this@BtHidServer.status("主机已断开，继续广播等待重连")
                    }
                }
            }
        }

        override fun onDescriptorReadRequest(
            device: BluetoothDevice?,
            requestId: Int,
            offset: Int,
            descriptor: BluetoothGattDescriptor?
        ) {
            val s = server ?: return
            val v = try {
                descriptor?.value ?: ByteArray(0)
            } catch (_: Throwable) {
                ByteArray(0)
            }
            reply(s, device, requestId, offset, v)
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice?,
            requestId: Int,
            descriptor: BluetoothGattDescriptor?,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?
        ) {
            val s = server ?: return
            if (descriptor?.uuid == DESC_CCCD && value != null && value.isNotEmpty()) {
                val on = value[0].toInt() != 0
                val ch = descriptor.characteristic
                val isKb = matchesReportId(ch, REPORT_ID_KEYBOARD)
                if (isKb) kbNotifyOn = on else mouseNotifyOn = on
                if (on) {
                    status("主机已连接：${safeName(device)}（${if (isKb) "键盘" else "鼠标"}就绪）")
                }
            }
            if (responseNeeded) {
                try {
                    s.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null)
                } catch (_: Throwable) {
                }
            }
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice?,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic?
        ) {
            val s = server ?: return
            val v = try {
                characteristic?.value ?: ByteArray(0)
            } catch (_: Throwable) {
                ByteArray(0)
            }
            reply(s, device, requestId, offset, v)
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice?,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic?,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?
        ) {
            val s = server ?: return
            // HID Control Point / Protocol Mode：记录即可，不需要特殊处理
            if (characteristic?.uuid == CHAR_PROTOCOL_MODE && value != null) {
                try {
                    @Suppress("DEPRECATION")
                    characteristic.value = value
                } catch (_: Throwable) {
                }
            }
            if (responseNeeded) {
                try {
                    s.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null)
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun matchesReportId(ch: BluetoothGattCharacteristic?, reportId: Int): Boolean {
        val ref = ch?.descriptors?.firstOrNull { it.uuid == DESC_REPORT_REF } ?: return false
        return try {
            ref.value?.getOrNull(0)?.toInt() == reportId
        } catch (_: Throwable) {
            false
        }
    }

    private fun reply(
        s: BluetoothGattServer,
        device: BluetoothDevice?,
        requestId: Int,
        offset: Int,
        value: ByteArray
    ) {
        val bytes = if (offset >= value.size) ByteArray(0) else value.copyOfRange(offset, value.size)
        try {
            s.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, bytes)
        } catch (_: Throwable) {
        }
    }

    private fun safeName(d: BluetoothDevice?): String = try {
        d?.name ?: d?.address ?: "未知设备"
    } catch (_: Throwable) {
        d?.address ?: "未知设备"
    }
}
