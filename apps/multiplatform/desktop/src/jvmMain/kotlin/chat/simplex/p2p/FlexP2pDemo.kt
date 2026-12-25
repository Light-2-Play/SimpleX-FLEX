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
          println("\n>>> Подключился Человек Б ($from). PQE-канал открыт, можно писать сообщения!")
          print("А > ")
        },
        onMessageReceived = { from, session, msg ->
          activeSession = session
          println("\n[Б ($from)]: ${msg.toString(Charsets.UTF_8)}")
          print("А > ")
        }
      )
      node.start()

      println("=== УЗЕЛ ЧЕЛОВЕКА А ЗАПУЩЕН ===")
      println("Локальный UDP-порт: ${node.localPort}")
      println("Инвайт для Человека Б:\n${id.exportInvite()}\n")

      // Фоновая публикация зашифрованного маяка в BitTorrent DHT каждые 10 минут
      val dhtJob = launch(Dispatchers.IO) {
        while (isActive) {
          val ext = node.dht.publishBeacon(id)
          println("\n[DHT] Маяк опубликован -> внешний адрес: ${ext ?: "не определён (проверь UDP/DHT)"}")
          print("А > ")
          delay(10 * 60_000L)
        }
      }

      // Интерактивная отправка сообщений от А к Б
      while (true) {
        val line = withContext(Dispatchers.IO) { stdin.readLine() } ?: break
        if (line == "/exit") break
        val sess = activeSession
        if (sess == null) {
          println("Пока никто не подключился. Ждём Человека Б...")
        } else if (line.isNotBlank()) {
          val ok = node.sendReliableMessage(sess, line.toByteArray(Charsets.UTF_8))
          println(if (ok) "  ✓ доставлено (ACK)" else "  ✗ таймаут доставки")
        }
        print("А > ")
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
          println("\n[А ($from)]: ${msg.toString(Charsets.UTF_8)}")
          print("Б > ")
        }
      )
      client.start()

      if (mode == "direct") {
        val hostPort = args.getOrNull(1) ?: error("Формат: direct 127.0.0.1:PORT flexp2p://...")
        inviteStr = args.getOrNull(2) ?: error("Не указан инвайт")
        val (h, p) = hostPort.split(":")
        targetAddr = InetSocketAddress(h, p.toInt())
      } else {
        inviteStr = args.getOrNull(1) ?: error("Формат: dht flexp2p://...")
        val peerPreview = FlexPqeCrypto.parseInvite(inviteStr)
        println("[DHT] Ищем зашифрованный маяк Человека А в BitTorrent Mainline DHT...")
        targetAddr = client.dht.resolvePeerBeacon(peerPreview)
          ?: error("Маяк не найден в DHT (проверь, успел ли А опубликоваться и не режет ли провайдер UDP)")
        println("[DHT] Найден адрес Человека А: $targetAddr")
      }

      val peer = FlexPqeCrypto.parseInvite(inviteStr)
      println("Выполняем PQE-рукопожатие (ML-KEM-768 + X25519) с $targetAddr...")
      val session = client.connect(peer, targetAddr)
      println(">>> PQE-канал установлен! Вводи сообщения (или /exit для выхода).")

      while (true) {
        print("Б > ")
        val line = withContext(Dispatchers.IO) { stdin.readLine() } ?: break
        if (line == "/exit") break
        if (line.isNotBlank()) {
          val ok = client.sendReliableMessage(session, line.toByteArray(Charsets.UTF_8))
          println(if (ok) "  ✓ доставлено (ACK)" else "  ✗ таймаут доставки")
        }
      }
      client.stop()
    }

    else -> println("Неизвестный режим: $mode. Используй: host | direct <ip:port> <invite> | dht <invite>")
  }
}
