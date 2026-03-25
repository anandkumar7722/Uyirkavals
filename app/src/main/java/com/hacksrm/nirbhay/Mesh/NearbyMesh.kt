package com.hacksrm.nirbhay

import android.content.Context
import android.util.Log
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import com.hacksrm.nirbhay.sos.SOSEngine
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

// ─────────────────────────────────────────────────────────────
// SOSPacket — identical data model to the old Bridgefy version
// ─────────────────────────────────────────────────────────────
data class SOSPacket(
    val userUUID: String,
    val lat: Double,
    val lng: Double,
    val timestamp: Long,
    val emergencyType: String,
    val hopCount: Int
) {
    fun toByteArray(): ByteArray {
        val json = JSONObject().apply {
            put("userUUID", userUUID)
            put("lat", lat)
            put("lng", lng)
            put("timestamp", timestamp)
            put("emergencyType", emergencyType)
            put("hopCount", hopCount)
        }
        return json.toString().toByteArray(StandardCharsets.UTF_8)
    }

    companion object {
        fun fromByteArray(data: ByteArray): SOSPacket? {
            return try {
                val json = JSONObject(String(data, StandardCharsets.UTF_8))
                SOSPacket(
                    userUUID = json.getString("userUUID"),
                    lat = json.getDouble("lat"),
                    lng = json.getDouble("lng"),
                    timestamp = json.getLong("timestamp"),
                    emergencyType = json.getString("emergencyType"),
                    hopCount = json.getInt("hopCount")
                )
            } catch (e: Exception) {
                Log.e("SOSPacket", "Failed to parse packet", e)
                null
            }
        }
    }
}

// ─────────────────────────────────────────────────────────────
// NearbyMesh — drop-in replacement for BridgefyMesh
//
// Uses Google Nearby Connections API (Strategy.P2P_CLUSTER)
// which automatically leverages BLE + Wi-Fi Direct for
// offline peer-to-peer communication.
// ─────────────────────────────────────────────────────────────
object NearbyMesh {

    private const val TAG = "NearbyMesh"
    private const val SERVICE_ID = "com.hacksrm.nirbhay.mesh"

    // AES key for simple message encryption (shared across all app instances)
    private const val ENCRYPTION_KEY = "NirbhayMeshSOS2024SecureKey!!"

    private var appContext: Context? = null
    private var connectionsClient: ConnectionsClient? = null
    private var localEndpointName: String = ""
    private var _isStarted = false

    // Connected peer endpoint IDs
    private val connectedPeers = mutableSetOf<String>()
    private val _peerCount = MutableStateFlow(0)
    val peerCount = _peerCount.asStateFlow()

    // Received messages (human-readable display strings)
    private val _messages = MutableStateFlow<List<String>>(emptyList())
    val messages = _messages.asStateFlow()

    // Parsed SOS packets
    private val _packets = MutableStateFlow<List<SOSPacket>>(emptyList())
    val packets = _packets.asStateFlow()

    // ── Nearby Connections Strategy ──────────────────────────
    // P2P_CLUSTER: many-to-many, best for mesh-style broadcast
    private val STRATEGY = Strategy.P2P_CLUSTER

    // ─────────────────────────────────────────────────────────
    // Init — call once from Application.onCreate()
    // ─────────────────────────────────────────────────────────
    fun init(context: Context) {
        if (appContext != null) return
        appContext = context.applicationContext
        connectionsClient = Nearby.getConnectionsClient(context.applicationContext)
        localEndpointName = "nirbhay-${UUID.randomUUID().toString().take(8)}"
        Log.d(TAG, "init() → endpoint=$localEndpointName")
    }

    // ─────────────────────────────────────────────────────────
    // Start — begin advertising & discovering simultaneously
    //         Call after runtime permissions are granted
    // ─────────────────────────────────────────────────────────
    fun start() {
        val client = connectionsClient ?: run {
            Log.w(TAG, "start() called before init() — ignoring")
            return
        }
        if (_isStarted) {
            Log.d(TAG, "start() skipped — already running")
            return
        }
        _isStarted = true

        // Advertise this device
        val advOptions = AdvertisingOptions.Builder()
            .setStrategy(STRATEGY)
            .build()

        client.startAdvertising(
            localEndpointName,
            SERVICE_ID,
            connectionLifecycleCallback,
            advOptions
        ).addOnSuccessListener {
            Log.d(TAG, "Advertising started")
        }.addOnFailureListener { e ->
            Log.e(TAG, "Advertising failed: ${e.message}")
        }

        // Discover other devices
        val discOptions = DiscoveryOptions.Builder()
            .setStrategy(STRATEGY)
            .build()

        client.startDiscovery(
            SERVICE_ID,
            endpointDiscoveryCallback,
            discOptions
        ).addOnSuccessListener {
            Log.d(TAG, "Discovery started")
        }.addOnFailureListener { e ->
            Log.e(TAG, "Discovery failed: ${e.message}")
        }

        Log.d(TAG, "start() complete — advertising + discovering")
    }

    // ─────────────────────────────────────────────────────────
    // Stop — clean up connections
    // ─────────────────────────────────────────────────────────
    fun stop() {
        val client = connectionsClient ?: return
        client.stopAdvertising()
        client.stopDiscovery()
        client.stopAllEndpoints()
        connectedPeers.clear()
        _peerCount.value = 0
        _isStarted = false
        Log.d(TAG, "stop() — all connections closed")
    }

    // ─────────────────────────────────────────────────────────
    // Public API — mirrors old BridgefyMesh interface
    // ─────────────────────────────────────────────────────────
    fun isStarted(): Boolean = _isStarted

    fun currentUserIdStr(): String = localEndpointName

    fun sendSos(packet: SOSPacket) {
        val client = connectionsClient
        if (client == null || !_isStarted) {
            Log.w(TAG, "Cannot send — NearbyMesh not started")
            return
        }
        val data = encrypt(packet.toByteArray())
        val payload = Payload.fromBytes(data)
        val peers = synchronized(connectedPeers) { connectedPeers.toList() }

        if (peers.isEmpty()) {
            Log.w(TAG, "No connected peers — SOS packet queued locally only")
            return
        }
        client.sendPayload(peers, payload)
            .addOnSuccessListener {
                Log.d(TAG, "Sent SOS to ${peers.size} peers: $packet")
            }
            .addOnFailureListener { e ->
                Log.e(TAG, "Send SOS failed: ${e.message}")
            }
    }

    fun sendTestMessage(text: String) {
        val client = connectionsClient
        if (client == null || !_isStarted) {
            Log.w(TAG, "Cannot send test — NearbyMesh not started")
            return
        }
        val data = encrypt(text.toByteArray(StandardCharsets.UTF_8))
        val payload = Payload.fromBytes(data)
        val peers = synchronized(connectedPeers) { connectedPeers.toList() }

        if (peers.isEmpty()) {
            Log.w(TAG, "No connected peers for test message")
            return
        }
        client.sendPayload(peers, payload)
        Log.d(TAG, "Sent test message to ${peers.size} peers: $text")
    }

    // ─────────────────────────────────────────────────────────
    // Endpoint Discovery Callback
    // ─────────────────────────────────────────────────────────
    private val endpointDiscoveryCallback = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(endpointId: String, info: DiscoveredEndpointInfo) {
            Log.d(TAG, "Discovered: $endpointId (${info.endpointName})")
            // Auto-connect to discovered peers
            connectionsClient?.requestConnection(
                localEndpointName,
                endpointId,
                connectionLifecycleCallback
            )?.addOnSuccessListener {
                Log.d(TAG, "Connection requested to $endpointId")
            }?.addOnFailureListener { e ->
                Log.w(TAG, "Connection request failed to $endpointId: ${e.message}")
            }
        }

        override fun onEndpointLost(endpointId: String) {
            Log.d(TAG, "Endpoint lost: $endpointId")
        }
    }

    // ─────────────────────────────────────────────────────────
    // Connection Lifecycle Callback
    // ─────────────────────────────────────────────────────────
    private val connectionLifecycleCallback = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(endpointId: String, info: ConnectionInfo) {
            Log.d(TAG, "Connection initiated: $endpointId (${info.endpointName})")
            // Auto-accept all connections (mesh behavior)
            connectionsClient?.acceptConnection(endpointId, payloadCallback)
        }

        override fun onConnectionResult(endpointId: String, result: ConnectionResolution) {
            when (result.status.statusCode) {
                ConnectionsStatusCodes.STATUS_OK -> {
                    Log.d(TAG, "Connected to: $endpointId")
                    synchronized(connectedPeers) {
                        connectedPeers.add(endpointId)
                        _peerCount.value = connectedPeers.size
                    }
                }
                ConnectionsStatusCodes.STATUS_CONNECTION_REJECTED -> {
                    Log.w(TAG, "Connection rejected by: $endpointId")
                }
                ConnectionsStatusCodes.STATUS_ERROR -> {
                    Log.e(TAG, "Connection error with: $endpointId")
                }
            }
        }

        override fun onDisconnected(endpointId: String) {
            Log.d(TAG, "Disconnected: $endpointId")
            synchronized(connectedPeers) {
                connectedPeers.remove(endpointId)
                _peerCount.value = connectedPeers.size
            }
        }
    }

    // ─────────────────────────────────────────────────────────
    // Payload Callback — handles incoming messages
    // ─────────────────────────────────────────────────────────
    private val payloadCallback = object : PayloadCallback() {
        override fun onPayloadReceived(endpointId: String, payload: Payload) {
            val raw = payload.asBytes() ?: return
            val data = decrypt(raw)
            val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())

            val packet = SOSPacket.fromByteArray(data)
            if (packet != null) {
                _packets.update { it + packet }

                val displayMessage = "[$time] SOS from ${packet.userUUID.take(8)}... | " +
                        "Type: ${packet.emergencyType} | " +
                        "Lat: ${packet.lat}, Lng: ${packet.lng} | " +
                        "Hops: ${packet.hopCount}"

                Log.d(TAG, "Received SOSPacket from $endpointId: $packet")
                _messages.update { it + displayMessage }

                // Forward to SOSEngine for persistence and relay
                try {
                    val ctx = appContext
                    if (ctx != null) {
                        CoroutineScope(Dispatchers.IO).launch {
                            try {
                                SOSEngine.handleIncomingMeshPacket(packet, ctx)
                            } catch (t: Throwable) {
                                Log.w(TAG, "SOSEngine.handleIncomingMeshPacket failed: ${t.message}")
                            }
                        }
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "Couldn't forward packet to SOSEngine: ${t.message}")
                }
            } else {
                // Non-SOS text message
                val text = String(data, StandardCharsets.UTF_8)
                val displayMessage = "[$time] $text"
                Log.d(TAG, "Received raw from $endpointId: $displayMessage")
                _messages.update { it + displayMessage }
            }
        }

        override fun onPayloadTransferUpdate(endpointId: String, update: PayloadTransferUpdate) {
            // Progress tracking for large payloads — not needed for small SOS packets
        }
    }

    // ─────────────────────────────────────────────────────────
    // Simple AES Encryption / Decryption
    // ─────────────────────────────────────────────────────────
    private fun getAesKey(): SecretKeySpec {
        val sha = MessageDigest.getInstance("SHA-256")
        val keyBytes = sha.digest(ENCRYPTION_KEY.toByteArray(StandardCharsets.UTF_8))
        return SecretKeySpec(keyBytes.copyOf(16), "AES")
    }

    private fun encrypt(data: ByteArray): ByteArray {
        return try {
            val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
            cipher.init(Cipher.ENCRYPT_MODE, getAesKey())
            cipher.doFinal(data)
        } catch (e: Exception) {
            Log.w(TAG, "Encryption failed, sending plain: ${e.message}")
            data
        }
    }

    private fun decrypt(data: ByteArray): ByteArray {
        return try {
            val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, getAesKey())
            cipher.doFinal(data)
        } catch (e: Exception) {
            Log.w(TAG, "Decryption failed, treating as plain: ${e.message}")
            data
        }
    }
}
