package com.celpoint.app.service

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import com.celpoint.core.common.logging.RingBufferLogger

class MdnsBroadcaster(
    private val context: Context,
    private val logger: RingBufferLogger
) {
    private val nsdManager: NsdManager? =
        context.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private var listener: NsdManager.RegistrationListener? = null

    fun register(port: Int) {
        val manager = nsdManager ?: return
        if (listener != null) return

        val serviceInfo = NsdServiceInfo().apply {
            serviceName = "celpoint"
            serviceType = "_celpoint._tcp."
            setPort(port)
        }

        val regListener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                logger.info("mDNS", "Servico registrado na LAN: ${info.serviceName} (porta $port)")
            }

            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                logger.warn("mDNS", "Falha ao registrar NSD: codigo $errorCode")
            }

            override fun onServiceUnregistered(info: NsdServiceInfo) {
                logger.info("mDNS", "Servico mDNS encerrado.")
            }

            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                logger.warn("mDNS", "Falha ao desregistrar mDNS: codigo $errorCode")
            }
        }

        listener = regListener
        runCatching {
            manager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, regListener)
        }.onFailure { err ->
            logger.warn("mDNS", "Erro ao iniciar NSD: ${err.message}")
            listener = null
        }
    }

    fun unregister() {
        val regListener = listener ?: return
        listener = null
        runCatching {
            nsdManager?.unregisterService(regListener)
        }
    }
}
