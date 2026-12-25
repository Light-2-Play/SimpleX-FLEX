package chat.simplex.p2p

import kotlinx.coroutines.*
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress

fun main(args: Array<String>) = runBlocking {
  val mode = args.firstOrNull()?.lowercase() ?: "host"
  val stdin = BufferedReader(InputStreamReader(System.`in`))

  when (mode) {
    "host" -> {
      val id = FlexPqeCrypto.generateIdentity()
      var activeSession: PqeSession? = null

      val node = FlexUdpTransport(
        identity = id,
        onPeerConnected = { from, session ->
          activeSession = session
          println("\n>>> Peer B connected ($from). PQE channel is open; you can send messages now.")
          print("A > ")
        },
        onMessageReceived = { from, session, msg ->
          activeSession = session
          println("\n[B ($from)]: ${msg.toString(Charsets.UTF_8)}")
          print("A > ")
        }
      )
      node.start()

      println("=== HOST NODE (PEER A) STARTED ===")
      println("Local UDP port: ${node.localPort}")
      println("Invite URI for Peer B:\n${id.exportInvite()}\n")

      // Periodically publish the encrypted beacon to BitTorrent DHT every 10 minutes
      val dhtJob = launch(Dispatchers.IO) {
        while (isActive) {
          val ext = node.dht.publishBeacon(id)
          println("\n[DHT] Beacon published -> external address: ${ext ?: "unresolved (check UDP/DHT access)"}")
          print("A > ")
          delay(10 * 60_000L)
        }
      }

      // Interactive loop for sending messages from A to B
      while (true) {
        val line = withContext(Dispatchers.IO) { stdin.readLine() } ?: break
        if (line == "/exit") break
        val sess = activeSession
        if (sess == null) {
          println("No peer connected yet. Waiting for Peer B...")
        } else if (line.isNotBlank()) {
          val ok = node.sendReliableMessage(sess, line.toByteArray(Charsets.UTF_8))
          println(if (ok) "  [OK] Delivered (ACK)" else "  [FAILED] Delivery timeout")
        }
        print("A > ")
      }

      dhtJob.cancel()
      node.stop()
    }

    "direct", "dht" -> {
      val targetAddr: InetSocketAddress
      val inviteStr: String

      val myId = FlexPqeCrypto.generateIdentity()
      val client = FlexUdpTransport(
        identity = myId,
        onMessageReceived = { from, _, msg ->
          println("\n[A ($from)]: ${msg.toString(Charsets.UTF_8)}")
          print("B > ")
        }
      )
      client.start()

      if (mode == "direct") {
        val hostPort = args.getOrNull(1) ?: error("Usage: direct 127.0.0.1:PORT flexp2p://...")
        inviteStr = args.getOrNull(2) ?: error("Missing invite URI")
        val (h, p) = hostPort.split(":")
        targetAddr = InetSocketAddress(h, p.toInt())
      } else {
        inviteStr = args.getOrNull(1) ?: error("Usage: dht flexp2p://...")
        val peerPreview = FlexPqeCrypto.parseInvite(inviteStr)
        println("[DHT] Looking up Peer A's encrypted beacon in BitTorrent Mainline DHT...")
        targetAddr = client.dht.resolvePeerBeacon(peerPreview)
          ?: error("Beacon not found in DHT (verify Peer A has published and UDP/DHT is not blocked)")
        println("[DHT] Resolved Peer A address: $targetAddr")
      }

      val peer = FlexPqeCrypto.parseInvite(inviteStr)
      println("Starting PQE handshake (ML-KEM-768 + X25519) with $targetAddr...")
      val session = client.connect(peer, targetAddr)
      println(">>> PQE channel established. Type messages (or /exit to quit).")

      while (true) {
        print("B > ")
        val line = withContext(Dispatchers.IO) { stdin.readLine() } ?: break
        if (line == "/exit") break
        if (line.isNotBlank()) {
          val ok = client.sendReliableMessage(session, line.toByteArray(Charsets.UTF_8))
          println(if (ok) "  [OK] Delivered (ACK)" else "  [FAILED] Delivery timeout")
        }
      }
      client.stop()
    }

    else -> println("Unknown mode: $mode. Usage: host | direct <ip:port> <invite> | dht <invite>")
  }
}
