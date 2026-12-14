package app.twinfile.ui

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import java.net.InetAddress

internal object LocalNetworkPermission {
    const val NAME = "android.permission.ACCESS_LOCAL_NETWORK"
    fun granted(context: Context): Boolean = Build.VERSION.SDK_INT < 37 ||
        ContextCompat.checkSelfPermission(context, NAME) == PackageManager.PERMISSION_GRANTED

    // Resolve on IO; public hosts do not require a permission prompt.
    fun localHost(host: String): Boolean = runCatching {
        InetAddress.getAllByName(host.trim().removePrefix("[").removeSuffix("]")).any { a ->
            val bytes = a.address
            a.isSiteLocalAddress || a.isLinkLocalAddress || a.isMulticastAddress ||
                (bytes.size == 16 && (bytes[0].toInt() and 0xfe) == 0xfc) ||
                (bytes.size == 4 && (bytes[0].toInt() and 255) == 100 && (bytes[1].toInt() and 192) == 64)
        }
    }.getOrDefault(host.endsWith(".local", true) || !host.contains('.'))
}
