package com.autumatic.autopass

import android.util.Base64
import org.bson.BsonBinary
import org.bson.BsonBinaryReader
import org.bson.BsonBinaryWriter
import org.bson.Document
import org.bson.codecs.DecoderContext
import org.bson.codecs.DocumentCodec
import org.bson.codecs.EncoderContext
import org.bson.io.BasicOutputBuffer
import java.io.Closeable
import java.io.DataInputStream
import java.io.EOFException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Pure-Kotlin MongoDB Wire Protocol (OP_MSG) + SCRAM-SHA-256/SCRAM-SHA-1 client.
 * Không dùng mongodb-driver-sync nên không bị lỗi thiếu javax.security.sasl / javax.naming trên Android.
 */
class MongoWireClient(rawUri: String) : Closeable {

    private data class ParsedUri(
        val username: String,
        val password: String,
        val hosts: List<Pair<String, Int>>,
        val authSource: String,
        val useTls: Boolean
    )

    private val parsed = parseUri(SrvResolver.resolveIfNeeded(rawUri))
    private val reqId = AtomicInteger(1)
    private val docCodec = DocumentCodec()
    private var socket: Socket? = null
    private var input: DataInputStream? = null

    init {
        connectAndAuth()
    }

    fun runCommand(db: String, command: Document): Document {
        val cmdWithDb = Document(command).append("\$db", db)
        val payloadBytes = encodeBson(cmdWithDb)

        val totalLen = 16 + 4 + 1 + payloadBytes.size
        val header = ByteBuffer.allocate(21).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(totalLen)
            putInt(reqId.getAndIncrement())
            putInt(0)
            putInt(2013) // OP_MSG
            putInt(0)    // flagBits
            put(0.toByte()) // section kind 0
        }.array()

        val sock = socket ?: throw IllegalStateException("Chưa kết nối MongoDB.")
        val out = sock.getOutputStream()
        out.write(header)
        out.write(payloadBytes)
        out.flush()

        val inp = input ?: throw IllegalStateException("Chưa có luồng đọc MongoDB.")
        val lenBuf = ByteArray(4)
        inp.readFully(lenBuf)
        val respLen = ByteBuffer.wrap(lenBuf).order(ByteOrder.LITTLE_ENDIAN).int
        if (respLen < 21 || respLen > 32 * 1024 * 1024) {
            throw IllegalStateException("Độ dài gói tin MongoDB không hợp lệ: $respLen")
        }

        val body = ByteArray(respLen - 4)
        inp.readFully(body)

        val meta = ByteBuffer.wrap(body, 0, 17).order(ByteOrder.LITTLE_ENDIAN)
        meta.int // requestID
        meta.int // responseTo
        val opCode = meta.int
        meta.int // flagBits
        val sectionKind = meta.get()
        if (opCode != 2013 || sectionKind.toInt() != 0) {
            throw IllegalStateException("Phản hồi MongoDB không phải OP_MSG chuẩn (opCode=$opCode)")
        }

        return decodeBson(body, 17, body.size - 17)
    }

    private fun connectAndAuth() {
        var targetHost = parsed.hosts.first()
        openSocket(targetHost.first, targetHost.second)

        val helloCmd = Document("hello", 1)
        if (parsed.username.isNotEmpty()) {
            helloCmd.append("saslSupportedMechs", "${parsed.authSource}.${parsed.username}")
        }
        var helloResp = runCommand("admin", helloCmd)

        val isPrimary = helloResp.getBoolean("isWritablePrimary", false) ||
            helloResp.getBoolean("ismaster", false)
        if (!isPrimary) {
            val primaryStr = helloResp.getString("primary")
            if (!primaryStr.isNullOrBlank()) {
                close()
                val parts = primaryStr.split(":")
                val pHost = parts[0]
                val pPort = parts.getOrNull(1)?.toIntOrNull() ?: 27017
                targetHost = pHost to pPort
                openSocket(targetHost.first, targetHost.second)
                helloResp = runCommand("admin", helloCmd)
            }
        }

        if (parsed.username.isNotEmpty()) {
            val mechs = helloResp.getList("saslSupportedMechs", String::class.java) ?: emptyList()
            val primarySha256 = mechs.contains("SCRAM-SHA-256") || !mechs.contains("SCRAM-SHA-1")
            try {
                authenticateScram(parsed.authSource, parsed.username, parsed.password, primarySha256)
            } catch (e: Exception) {
                val fallbackSha256 = !primarySha256
                if (mechs.isEmpty() || mechs.contains(if (fallbackSha256) "SCRAM-SHA-256" else "SCRAM-SHA-1")) {
                    authenticateScram(parsed.authSource, parsed.username, parsed.password, fallbackSha256)
                } else {
                    throw e
                }
            }
        }
    }

    private fun openSocket(host: String, port: Int) {
        val rawSocket = Socket()
        rawSocket.connect(InetSocketAddress(host, port), 15_000)
        rawSocket.soTimeout = 20_000
        val finalSocket: Socket = if (parsed.useTls) {
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val ssl = factory.createSocket(rawSocket, host, port, true) as SSLSocket
            ssl.startHandshake()
            ssl
        } else {
            rawSocket
        }
        socket = finalSocket
        input = DataInputStream(finalSocket.getInputStream())
    }

    private fun authenticateScram(
        authDb: String,
        user: String,
        password: String,
        useSha256: Boolean
    ) {
        val mechanism = if (useSha256) "SCRAM-SHA-256" else "SCRAM-SHA-1"
        val hashAlg = if (useSha256) "SHA-256" else "SHA-1"
        val hmacAlg = if (useSha256) "HmacSHA256" else "HmacSHA1"
        val pbkdf2Alg = if (useSha256) "PBKDF2WithHmacSHA256" else "PBKDF2WithHmacSHA1"
        val keyLenBits = if (useSha256) 256 else 160

        val nonceBytes = ByteArray(18)
        SecureRandom().nextBytes(nonceBytes)
        val clientNonce = Base64.encodeToString(nonceBytes, Base64.NO_WRAP)

        val safeUser = user.replace("=", "=3D").replace(",", "=2C")
        val clientFirstBare = "n=$safeUser,r=$clientNonce"
        val clientFirstMsg = "n,,$clientFirstBare"

        val startResp = runCommand(
            authDb,
            Document("saslStart", 1)
                .append("mechanism", mechanism)
                .append("payload", BsonBinary(clientFirstMsg.toByteArray(Charsets.UTF_8)))
                .append("autoAuthorize", 1)
        )
        checkOk(startResp, "saslStart")

        val convId = startResp["conversationId"]
        val serverFirstBytes = (startResp["payload"] as? org.bson.types.Binary)?.data
            ?: throw IllegalStateException("Thiếu payload từ saslStart")
        val serverFirstStr = String(serverFirstBytes, Charsets.UTF_8)

        val fields = serverFirstStr.split(",").associate { part ->
            val idx = part.indexOf('=')
            if (idx > 0) part.substring(0, idx) to part.substring(idx + 1) else part to ""
        }
        val serverNonce = fields["r"] ?: throw IllegalStateException("Thiếu server nonce")
        val saltB64 = fields["s"] ?: throw IllegalStateException("Thiếu salt")
        val iterations = fields["i"]?.toIntOrNull() ?: throw IllegalStateException("Thiếu iterations")

        if (!serverNonce.startsWith(clientNonce)) {
            throw IllegalStateException("Server nonce không khớp client nonce")
        }

        val salt = Base64.decode(saltB64, Base64.DEFAULT)
        // MongoDB SCRAM-SHA-1 dùng md5Hex("username:mongo:password"), còn SCRAM-SHA-256 dùng password gốc
        val scramSecret = if (useSha256) {
            password
        } else {
            md5Hex("$user:mongo:$password")
        }
        val saltedPassword = pbkdf2(scramSecret, salt, iterations, pbkdf2Alg, keyLenBits)
        val clientKey = hmac(hmacAlg, saltedPassword, "Client Key".toByteArray(Charsets.UTF_8))
        val storedKey = MessageDigest.getInstance(hashAlg).digest(clientKey)

        val clientFinalWithoutProof = "c=biws,r=$serverNonce"
        val authMessage = "$clientFirstBare,$serverFirstStr,$clientFinalWithoutProof"
        val clientSignature = hmac(hmacAlg, storedKey, authMessage.toByteArray(Charsets.UTF_8))

        val clientProof = ByteArray(clientKey.size) { i ->
            (clientKey[i].toInt() xor clientSignature[i].toInt()).toByte()
        }
        val proofB64 = Base64.encodeToString(clientProof, Base64.NO_WRAP)
        val clientFinalMsg = "$clientFinalWithoutProof,p=$proofB64"

        var contResp = runCommand(
            authDb,
            Document("saslContinue", 1)
                .append("conversationId", convId)
                .append("payload", BsonBinary(clientFinalMsg.toByteArray(Charsets.UTF_8)))
        )
        checkOk(contResp, "saslContinue")

        while (!contResp.getBoolean("done", false)) {
            contResp = runCommand(
                authDb,
                Document("saslContinue", 1)
                    .append("conversationId", convId)
                    .append("payload", BsonBinary(ByteArray(0)))
            )
            checkOk(contResp, "saslContinue final")
        }
    }

    private fun checkOk(doc: Document, step: String) {
        val ok = (doc["ok"] as? Number)?.toDouble() ?: 0.0
        if (ok != 1.0) {
            val errmsg = doc.getString("errmsg") ?: doc.toJson()
            throw IllegalStateException("MongoDB $step thất bại: $errmsg")
        }
    }

    private fun md5Hex(input: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun pbkdf2(
        password: String,
        salt: ByteArray,
        iterations: Int,
        alg: String,
        keyLenBits: Int
    ): ByteArray {
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, keyLenBits)
        return SecretKeyFactory.getInstance(alg).generateSecret(spec).encoded
    }

    private fun hmac(alg: String, key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance(alg)
        mac.init(SecretKeySpec(key, alg))
        return mac.doFinal(data)
    }

    private fun encodeBson(doc: Document): ByteArray {
        val buffer = BasicOutputBuffer()
        BsonBinaryWriter(buffer).use { writer ->
            docCodec.encode(writer, doc, EncoderContext.builder().build())
        }
        return buffer.toByteArray()
    }

    private fun decodeBson(bytes: ByteArray, offset: Int, length: Int): Document {
        val bb = ByteBuffer.wrap(bytes, offset, length)
        BsonBinaryReader(bb).use { reader ->
            return docCodec.decode(reader, DecoderContext.builder().build())
        }
    }

    private fun parseUri(uri: String): ParsedUri {
        val trimmed = uri.trim()
        if (!trimmed.startsWith("mongodb://")) {
            throw IllegalArgumentException("URI phải bắt đầu bằng mongodb:// hoặc mongodb+srv://")
        }
        val body = trimmed.removePrefix("mongodb://")
        val slashIdx = body.indexOf('/')
        val authority = if (slashIdx >= 0) body.substring(0, slashIdx) else body
        val query = if (slashIdx >= 0) body.substring(slashIdx).substringAfter('?', "") else ""

        val atIdx = authority.lastIndexOf('@')
        val (user, pass, hostsStr) = if (atIdx >= 0) {
            val creds = authority.substring(0, atIdx)
            val colonIdx = creds.indexOf(':')
            val u = if (colonIdx >= 0) creds.substring(0, colonIdx) else creds
            val p = if (colonIdx >= 0) creds.substring(colonIdx + 1) else ""
            Triple(
                URLDecoder.decode(u, "UTF-8"),
                URLDecoder.decode(p, "UTF-8"),
                authority.substring(atIdx + 1)
            )
        } else {
            Triple("", "", authority)
        }

        val hosts = hostsStr.split(",").filter { it.isNotBlank() }.map { item ->
            val parts = item.trim().split(":")
            val h = parts[0]
            val p = parts.getOrNull(1)?.toIntOrNull() ?: 27017
            h to p
        }

        val params = query.split("&").filter { it.contains("=") }.associate {
            val idx = it.indexOf('=')
            it.substring(0, idx).lowercase() to it.substring(idx + 1)
        }
        val authSource = params["authsource"] ?: "admin"
        val useTls = params["tls"]?.equals("true", true) == true ||
            params["ssl"]?.equals("true", true) == true

        return ParsedUri(user, pass, hosts, authSource, useTls)
    }

    override fun close() {
        try {
            input?.close()
        } catch (_: Exception) {
        }
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        input = null
        socket = null
    }
}
