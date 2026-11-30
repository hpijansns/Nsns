package com.remotescreen.app

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.database.*
import org.webrtc.*

class ShareService : Service() {
    companion object {
        const val ACTION_START = "start"; const val ACTION_STOP = "stop"
        @Volatile var running = false
        var onStatus: ((String) -> Unit)? = null
    }

    private var factory: PeerConnectionFactory? = null
    private var egl: EglBase? = null
    private var capturer: ScreenCapturerAndroid? = null
    private var helper: SurfaceTextureHelper? = null
    private var source: VideoSource? = null
    private var track: VideoTrack? = null
    private var pc: PeerConnection? = null
    private var sessionRef: DatabaseReference? = null
    private val listeners = mutableListOf<Pair<Query, Any>>()
    private val pendingIce = mutableListOf<IceCandidate>()
    private var remoteSet = false

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopAll(); return START_NOT_STICKY }
        if (intent?.action != ACTION_START || running) return START_NOT_STICKY
        goForeground()
        running = true
        try {
            @Suppress("DEPRECATION")
            val data = intent.getParcelableExtra<Intent>("data")!!
            startSession(data, intent.getStringExtra("sid")!!, intent.getStringExtra("hash")!!, intent.getStringExtra("alias")!!)
        } catch (e: Exception) { e.printStackTrace(); stopAll() }
        return START_NOT_STICKY
    }

    private fun goForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel("share", "Screen sharing", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 0, Intent(this, ShareService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(this, "share").setSmallIcon(android.R.drawable.ic_menu_share)
            .setContentTitle("Screen sharing active").setContentText("Aapki screen share ho rahi hai")
            .setOngoing(true).addAction(0, "STOP", stop).build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION) else startForeground(1, n)
    }

    private fun startSession(data: Intent, sid: String, hash: String, alias: String) {
        if (FirebaseApp.getApps(this).isEmpty()) {
            FirebaseApp.initializeApp(this, FirebaseOptions.Builder()
                .setApiKey("AIzaSyAQysDZkvCf5m7TZrqck7zxb1EiTpRhFuk")
                .setApplicationId("1:673121898826:web:af3f82f486638b61af71b3")
                .setProjectId("remotescreen-4dc1a")
                .setDatabaseUrl("https://remotescreen-4dc1a-default-rtdb.firebaseio.com").build())
        }
        val db = FirebaseDatabase.getInstance()
        val ref = db.getReference("sessions/$sid"); sessionRef = ref

        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(applicationContext).createInitializationOptions())
        val e = EglBase.create(); egl = e
        val f = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(e.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(e.eglBaseContext)).createPeerConnectionFactory()
        factory = f

        val cap = ScreenCapturerAndroid(data, object : android.media.projection.MediaProjection.Callback() {
            override fun onStop() { stopAll() }
        }); capturer = cap
        val src = f.createVideoSource(true); source = src
        val h = SurfaceTextureHelper.create("capture", e.eglBaseContext); helper = h
        cap.initialize(h, applicationContext, src.capturerObserver)
        val dm = resources.displayMetrics
        cap.startCapture(dm.widthPixels / 2, dm.heightPixels / 2, 15)
        val t = f.createVideoTrack("screen", src); track = t

        val cfg = PeerConnection.RTCConfiguration(listOf(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer()))
        val p = f.createPeerConnection(cfg, object : PeerConnection.Observer {
            override fun onIceCandidate(c: IceCandidate) {
                ref.child("ownerCandidates").push().setValue(mapOf("candidate" to c.sdp, "sdpMid" to c.sdpMid, "sdpMLineIndex" to c.sdpMLineIndex))
            }
            override fun onConnectionChange(s: PeerConnection.PeerConnectionState) {
                when (s) {
                    PeerConnection.PeerConnectionState.CONNECTED -> onStatus?.invoke("LIVE STREAMING")
                    PeerConnection.PeerConnectionState.DISCONNECTED, PeerConnection.PeerConnectionState.FAILED -> stopAll()
                    else -> {}
                }
            }
            override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {}
            override fun onIceConnectionReceivingChange(b: Boolean) {}
            override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidatesRemoved(c: Array<out IceCandidate>?) {}
            override fun onAddStream(s: MediaStream?) {}
            override fun onRemoveStream(s: MediaStream?) {}
            override fun onDataChannel(d: DataChannel?) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(r: RtpReceiver?, s: Array<out MediaStream>?) {}
        })!!
        pc = p
        p.addTrack(t, listOf("stream"))

        ref.setValue(mapOf("deviceName" to alias, "pairingCodeHash" to hash, "status" to "waiting",
            "createdAt" to ServerValue.TIMESTAMP, "ownerConnected" to true, "viewerConnected" to false))
        ref.onDisconnect().removeValue()

        p.createOffer(object : SimpleSdp() {
            override fun onCreateSuccess(sdp: SessionDescription) {
                p.setLocalDescription(SimpleSdp(), sdp)
                ref.updateChildren(mapOf("offer" to mapOf("type" to "offer", "sdp" to sdp.description), "status" to "offered"))
            }
        }, MediaConstraints())

        val ansL = object : ValueEventListener {
            override fun onDataChange(s: DataSnapshot) {
                if (remoteSet || !s.exists()) return
                val sdp = s.child("sdp").getValue(String::class.java) ?: return
                remoteSet = true
                p.setRemoteDescription(object : SimpleSdp() {
                    override fun onSetSuccess() { synchronized(pendingIce) { pendingIce.forEach { p.addIceCandidate(it) }; pendingIce.clear() } }
                }, SessionDescription(SessionDescription.Type.ANSWER, sdp))
            }
            override fun onCancelled(e: DatabaseError) {}
        }
        ref.child("answer").addValueEventListener(ansL); listeners += ref.child("answer") to ansL

        val candQ = ref.child("viewerCandidates")
        val candL = object : ChildEventListener {
            override fun onChildAdded(s: DataSnapshot, prev: String?) {
                val c = IceCandidate(s.child("sdpMid").getValue(String::class.java) ?: "0",
                    (s.child("sdpMLineIndex").getValue(Int::class.java) ?: 0), s.child("candidate").getValue(String::class.java) ?: return)
                synchronized(pendingIce) { if (remoteSet && p.remoteDescription != null) p.addIceCandidate(c) else pendingIce += c }
            }
            override fun onChildChanged(s: DataSnapshot, p: String?) {}
            override fun onChildRemoved(s: DataSnapshot) {}
            override fun onChildMoved(s: DataSnapshot, p: String?) {}
            override fun onCancelled(e: DatabaseError) {}
        }
        candQ.addChildEventListener(candL); listeners += candQ to candL

        val vL = object : ValueEventListener {
            override fun onDataChange(s: DataSnapshot) { if (s.getValue(Boolean::class.java) == true) onStatus?.invoke("VIEWER CONNECTED") }
            override fun onCancelled(e: DatabaseError) {}
        }
        ref.child("viewerConnected").addValueEventListener(vL); listeners += ref.child("viewerConnected") to vL
    }

    @Synchronized private fun stopAll() {
        if (!running) { stopSelf(); return }
        running = false
        listeners.forEach { (q, l) -> try { if (l is ValueEventListener) q.removeEventListener(l) else if (l is ChildEventListener) q.removeEventListener(l) } catch (_: Exception) {} }
        listeners.clear()
        try { sessionRef?.removeValue() } catch (_: Exception) {}
        try { capturer?.stopCapture() } catch (_: Exception) {}
        capturer?.dispose(); track?.dispose(); source?.dispose(); helper?.dispose(); pc?.close(); pc?.dispose(); factory?.dispose(); egl?.release()
        capturer = null; track = null; source = null; helper = null; pc = null; factory = null; egl = null; remoteSet = false
        onStatus?.invoke("STANDBY")
        stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
    }

    override fun onDestroy() { if (running) stopAll(); super.onDestroy() }
}

open class SimpleSdp : SdpObserver {
    override fun onCreateSuccess(sdp: SessionDescription) {}
    override fun onSetSuccess() {}
    override fun onCreateFailure(e: String?) {}
    override fun onSetFailure(e: String?) {}
}
