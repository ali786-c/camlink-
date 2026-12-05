package com.zedgehost.camlink.discovery

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log

/**
 * mDNS discovery: advertises `_camlink._tcp` on the local network so the
 * Windows app can find this phone without the user typing an IP address.
 * TXT record carries the pairing token; the Windows app still needs the
 * token from the QR code on first pairing.
 */
class MdnsAdvertiser(private val context: Context) {
    private val nsdManager: NsdManager? =
        context.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private var registrationListener: NsdManager.RegistrationListener? = null

    fun start(port: Int, token: String) {
        val manager = nsdManager ?: return
        val serviceInfo = NsdServiceInfo().apply {
            serviceName = Pairing.SERVICE_NAME
            serviceType = Pairing.SERVICE_TYPE
            this.port = port
            // NsdServiceInfo.setAttribute(String, String) only exists from
            // API 34 (Android 14). On older phones the service still
            // advertises, just without the TXT records.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                setAttribute("token", token)
                setAttribute("version", "1")
            }
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                Log.i(TAG, "mDNS registered as ${info.serviceName}")
            }

            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.e(TAG, "mDNS registration failed: $errorCode")
            }

            override fun onServiceUnregistered(info: NsdServiceInfo) {
                Log.i(TAG, "mDNS unregistered")
            }

            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.e(TAG, "mDNS unregistration failed: $errorCode")
            }
        }
        registrationListener = listener
        manager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
    }

    fun stop() {
        val manager = nsdManager ?: return
        registrationListener?.let { manager.unregisterService(it) }
        registrationListener = null
    }

    companion object {
        private const val TAG = "MdnsAdvertiser"
    }
}
