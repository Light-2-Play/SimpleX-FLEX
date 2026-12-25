package chat.simplex.p2p

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

data class SavedP2pPeer(
  val id: String,
  val name: String,
  val inviteUri: String,
  val lastDirectAddr: String = ""
)

class FlexP2pStorage(private val baseDir: File) {
  private val identityFile get() = File(baseDir, "identity.bin")
  private val dhtNodesFile get() = File(baseDir, "dht_nodes.bin")
  private val peersFile get() = File(baseDir, "peers.bin")

  init {
    if (!baseDir.exists()) baseDir.mkdirs()
  }

  fun loadOrCreateIdentity(): FlexPqeCrypto.NodeIdentity {
    loadIdentity()?.let { return it }
    return FlexPqeCrypto.generateIdentity().also { saveIdentity(it) }
  }

  fun loadIdentity(): FlexPqeCrypto.NodeIdentity? = runCatching {
    val f = identityFile
    if (!f.exists() || f.length() == 0L) return null
    DataInputStream(BufferedInputStream(f.inputStream())).use { inp ->
      val version = inp.readByte().toInt()
      if (version != 1) return null
      FlexPqeCrypto.NodeIdentity(
        mlKemPub = readBytes(inp),
        mlKemPriv = readBytes(inp),
        x25519Pub = readBytes(inp),
        x25519Priv = readBytes(inp),
        ed25519Pub = readBytes(inp),
        ed25519Priv = readBytes(inp),
        dhtSecret = readBytes(inp)
      )
    }
  }.getOrNull()

  fun saveIdentity(id: FlexPqeCrypto.NodeIdentity) {
    runCatching {
      if (!baseDir.exists()) baseDir.mkdirs()
      val tmp = File(baseDir, "identity.bin.tmp")
      DataOutputStream(BufferedOutputStream(tmp.outputStream())).use { out ->
        out.writeByte(1)
        writeBytes(out, id.mlKemPub)
        writeBytes(out, id.mlKemPriv)
        writeBytes(out, id.x25519Pub)
        writeBytes(out, id.x25519Priv)
        writeBytes(out, id.ed25519Pub)
        writeBytes(out, id.ed25519Priv)
        writeBytes(out, id.dhtSecret)
      }
      if (identityFile.exists()) identityFile.delete()
      tmp.renameTo(identityFile)
    }
  }

  fun loadDhtNodes(): ByteArray? = runCatching {
    val f = dhtNodesFile
    if (f.exists() && f.length() > 0L) f.readBytes() else null
  }.getOrNull()

  fun saveDhtNodes(compactNodes: ByteArray) {
    if (compactNodes.isEmpty()) return
    runCatching {
      if (!baseDir.exists()) baseDir.mkdirs()
      dhtNodesFile.writeBytes(compactNodes)
    }
  }

  fun loadPeers(): List<SavedP2pPeer> = runCatching {
    val f = peersFile
    if (!f.exists() || f.length() == 0L) return emptyList()
    DataInputStream(BufferedInputStream(f.inputStream())).use { inp ->
      val version = inp.readByte().toInt()
      if (version != 1) return emptyList()
      val count = inp.readInt().coerceIn(0, 500)
      val list = ArrayList<SavedP2pPeer>(count)
      repeat(count) {
        list.add(
          SavedP2pPeer(
            id = inp.readUTF(),
            name = inp.readUTF(),
            inviteUri = inp.readUTF(),
            lastDirectAddr = inp.readUTF()
          )
        )
      }
      list
    }
  }.getOrDefault(emptyList())

  fun savePeers(peers: List<SavedP2pPeer>) {
    runCatching {
      if (!baseDir.exists()) baseDir.mkdirs()
      val tmp = File(baseDir, "peers.bin.tmp")
      DataOutputStream(BufferedOutputStream(tmp.outputStream())).use { out ->
        out.writeByte(1)
        out.writeInt(peers.size)
        for (p in peers) {
          out.writeUTF(p.id)
          out.writeUTF(p.name)
          out.writeUTF(p.inviteUri)
          out.writeUTF(p.lastDirectAddr)
        }
      }
      if (peersFile.exists()) peersFile.delete()
      tmp.renameTo(peersFile)
    }
  }

  private fun writeBytes(out: DataOutputStream, bytes: ByteArray) {
    out.writeInt(bytes.size)
    out.write(bytes)
  }

  private fun readBytes(inp: DataInputStream): ByteArray {
    val len = inp.readInt()
    require(len in 0..65536) { "Corrupted P2P storage field length: $len" }
    return ByteArray(len).also { inp.readFully(it) }
  }
}
