package com.opencapture.openpocketcine.sony

import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.jcraft.jsch.SocketFactory
import com.jcraft.jsch.UIKeyboardInteractive
import com.jcraft.jsch.UserInfo
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Sony "Access Authentication": the camera's PTP/IP service is reached through SSH (port 22)
 * with the user and password the camera shows; PTP/IP then runs on a local forwarded port.
 * The host key is trusted on first use and must match afterwards.
 */
class SonySshTunnel(
    private val host: String,
    private val user: String,
    private val password: String,
    /** Fingerprint accepted earlier; empty = accept and report the one the camera shows. */
    private val expectedHostKey: String,
    private val bind: (Socket) -> Unit,
) {
    class HostKeyChanged(val fingerprint: String) :
        java.io.IOException("The camera's SSH key changed ($fingerprint). Remove and add the camera again.")

    private var session: Session? = null

    /** The fingerprint of the camera's host key once [open] succeeded. */
    var hostKey: String = ""
        private set

    /** Opens the tunnel and returns the local port that reaches the camera's PTP/IP service. */
    fun open(timeoutMs: Int = 10_000): Int {
        val jsch = JSch()
        val s = jsch.getSession(user, host, SSH_PORT)
        s.setPassword(password)
        // Sony's sshd asks for the password by keyboard-interactive.
        s.userInfo = object : UserInfo, UIKeyboardInteractive {
            override fun getPassphrase(): String? = null
            override fun getPassword(): String = password
            override fun promptPassword(message: String?): Boolean = true
            override fun promptPassphrase(message: String?): Boolean = false
            override fun promptYesNo(message: String?): Boolean = true
            override fun showMessage(message: String?) = Unit
            override fun promptKeyboardInteractive(
                destination: String?, name: String?, instruction: String?, prompt: Array<out String>?, echo: BooleanArray?,
            ): Array<String> = Array(prompt?.size ?: 0) { password }
        }
        s.setConfig("StrictHostKeyChecking", "no")
        s.setConfig("PreferredAuthentications", "keyboard-interactive,password")
        s.setSocketFactory(object : SocketFactory {
            override fun createSocket(host: String, port: Int): Socket {
                val socket = Socket()
                bind(socket)
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(host, port), timeoutMs)
                return socket
            }

            override fun getInputStream(socket: Socket): InputStream = socket.getInputStream()
            override fun getOutputStream(socket: Socket): OutputStream = socket.getOutputStream()
        })
        s.timeout = timeoutMs
        s.serverAliveInterval = 5_000
        s.connect(timeoutMs)
        val fingerprint = s.hostKey?.getFingerPrint(jsch).orEmpty()
        if (expectedHostKey.isNotEmpty() && fingerprint.isNotEmpty() && fingerprint != expectedHostKey) {
            s.disconnect()
            throw HostKeyChanged(fingerprint)
        }
        hostKey = fingerprint
        session = s
        return s.setPortForwardingL("127.0.0.1", 0, "127.0.0.1", PtpIp.PORT)
    }

    val isOpen: Boolean get() = session?.isConnected == true

    fun close() {
        runCatching { session?.disconnect() }
        session = null
    }

    companion object {
        const val SSH_PORT = 22
    }
}
