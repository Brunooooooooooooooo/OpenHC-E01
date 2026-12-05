package io.github.gcbond.openhc

import android.content.Context
import android.os.Build
import io.github.gcbond.openhc.core.common.identity.HostIdentity
import io.github.gcbond.openhc.core.common.identity.IdentityAssets
import io.github.gcbond.openhc.platform.model.CarModelNames
import io.github.gcbond.openhc.identity.IdentityJson
import io.github.gcbond.openhc.identity.IdentityResolution
import io.github.gcbond.openhc.identity.StoredText
import java.io.FileNotFoundException
import java.io.IOException

/**
 * 读车机的连接参数：安装包里的 `openhc-identity.json`（不进仓库，构建时打进安装包，见 app/build.gradle.kts）。
 * 缺少或不能用（例如有人把文件改坏了）时报出来，见 [IdentityResolution]。
 */
object IdentityLoader {

    sealed interface Result {
        class Loaded(val assets: IdentityAssets) : Result
        object Missing : Result

        /** [reason] 不含密钥内容。 */
        class Invalid(val reason: String) : Result
    }

    /**
     * 读安装包里的身份，再把手机上显示的车机名换成这台车的车型（认得出车型代码时）：吉利 ICON 上是 `ICON`。
     * 两处一起换：认证握手里的 `CAR_BRAND`（华为文档：显示在手机 HiCar 首页车标图标下面的一行字，安装包里原来是 `car`）
     * 和设备信息里的 `deviceName`。车机 ID 只由车型编号、子编号和蓝牙地址算出，改名不影响配对。
     */
    fun load(context: Context): Result {
        val resolved = IdentityResolution.resolve(readBundled(context))
        val assets = (resolved as? Result.Loaded)?.assets ?: return resolved
        val name = CarModelNames.nameForDevice(Build.DEVICE, Build.MODEL) ?: assets.host.deviceName
        return if (name == assets.host.deviceName) resolved else Result.Loaded(assets.withHost(assets.host.withName(name)))
    }

    private fun HostIdentity.withName(name: String) = HostIdentity(modelId, subModelId, name, name)

    private fun readBundled(context: Context): StoredText = try {
        context.assets.open(IdentityAssets.ASSET_FILE_NAME).use { StoredText.Present(IdentityJson.decodeUtf8(IdentityJson.readLimited(it))) }
    } catch (e: FileNotFoundException) {
        StoredText.Absent
    } catch (e: IOException) {
        StoredText.Unreadable(e.message ?: e.javaClass.simpleName)
    }
}
