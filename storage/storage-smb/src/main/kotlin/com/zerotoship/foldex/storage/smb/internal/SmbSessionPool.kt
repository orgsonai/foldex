// SPDX-License-Identifier: MIT
// Copyright (c) 2026 Zero to Ship

package com.zerotoship.foldex.storage.smb.internal

import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection as SmbjConnection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import com.zerotoship.foldex.core.data.repo.ConnectionRepository
import com.zerotoship.foldex.core.model.Connection
import com.zerotoship.foldex.core.model.Credential
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 接続ごとに smbj の Connection / Session / DiskShare を遅延生成 + キャッシュする。
 * 切断は [release] か [closeAll] で行う。
 */
@Singleton
internal class SmbSessionPool @Inject constructor(
    private val repository: ConnectionRepository,
) {
    private val mutex = Mutex()
    private val client: SMBClient = SMBClient(
        SmbConfig.builder()
            .withAuthenticators(listOf(AnonymousKeyNtlmAuthenticator.NamedFactory()))
            .build(),
    )
    private val cache = mutableMapOf<String, Holder>()

    /** Disk share を取得する。未接続 / Connection 設定が変わっていたら張り直す。 */
    suspend fun acquire(connectionId: String): DiskShare {
        mutex.withLock {
            val connection = repository.findById(connectionId)
                ?: error("Connection not found: $connectionId")
            require(connection is Connection.Smb) {
                "SmbSessionPool only handles Connection.Smb (got ${connection::class.simpleName})"
            }
            cache[connectionId]?.let { holder ->
                // トランスポート (TCP) と共有ツリーの両方が生きていて、かつキャッシュ時の
                // host/port/share/username/domain が現在の Connection と一致するなら再利用。
                // share.isConnected だけだと TCP が切れていてもツリー側のフラグが true のまま残り、
                // 死んだセッションを再利用し続けてしまうため connection.isConnected も併せて見る。
                // 一致しなければ張り直す (= 共有名や認証情報を編集したら即時反映)。
                if (holder.connection.isConnected && holder.share.isConnected && holder.matches(connection)) {
                    return holder.share
                }
                close(holder)
                cache.remove(connectionId)
            }
            val credential = repository.loadCredential(connectionId) ?: Credential.Anonymous
            val holder = open(connection, credential)
            cache[connectionId] = holder
            return holder.share
        }
    }

    /** 単一接続の切断 (タイムアウトや UI からの明示切断時)。 */
    suspend fun release(connectionId: String) {
        mutex.withLock {
            cache.remove(connectionId)?.let { close(it) }
        }
    }

    /** 全接続を切断 (Provider.disconnect() 用)。 */
    suspend fun closeAll() {
        mutex.withLock {
            cache.values.forEach { close(it) }
            cache.clear()
        }
    }

    private suspend fun open(connection: Connection.Smb, credential: Credential): Holder {
        val authContext = when (credential) {
            is Credential.Password -> {
                val passwordChars = String(credential.secret, Charsets.UTF_8).toCharArray()
                AuthenticationContext(
                    connection.username.orEmpty(),
                    passwordChars,
                    connection.domain,
                )
            }
            is Credential.Anonymous -> AuthenticationContext.anonymous()
            is Credential.SshPrivateKey ->
                error("SSH private key credential is not valid for SMB")
        }
        // バックグラウンド同期は端末をスリープから起こした直後に始まることがある。
        // Android が「ネットワーク接続済み」と判定した時点でも、LAN 側の経路/ARP がまだ
        // 復帰しておらず最初の connect だけ EHOSTUNREACH になるため、TCP 接続段階に限って
        // 短時間再試行する。認証・共有接続の失敗は設定不備の可能性があるので再試行しない。
        val smbjConn: SmbjConnection = connectWithRetry(connection)
        val session: Session = try {
            smbjConn.authenticate(authContext)
        } catch (t: Throwable) {
            runCatching { smbjConn.close() }
            throw t
        }
        val share = try {
            session.connectShare(connection.share) as? DiskShare
                ?: error("Share is not a DiskShare: ${connection.share}")
        } catch (t: Throwable) {
            runCatching { session.close() }
            runCatching { smbjConn.close() }
            throw t
        }
        return Holder(
            spec = connection,
            connection = smbjConn,
            session = session,
            share = share,
        )
    }

    private suspend fun connectWithRetry(connection: Connection.Smb): SmbjConnection {
        var lastError: IOException? = null
        repeat(CONNECT_ATTEMPTS) { attempt ->
            try {
                return client.connect(connection.host, connection.port)
            } catch (e: IOException) {
                lastError = e
                if (attempt < CONNECT_ATTEMPTS - 1) delay(CONNECT_RETRY_DELAYS_MS[attempt])
            }
        }
        throw checkNotNull(lastError)
    }

    private fun close(holder: Holder) {
        runCatching { holder.share.close() }
        runCatching { holder.session.close() }
        runCatching { holder.connection.close() }
    }

    private data class Holder(
        /** プール時点の接続設定。再利用判定 (host/port/share/username/domain 一致) に使う。 */
        val spec: Connection.Smb,
        val connection: SmbjConnection,
        val session: Session,
        val share: DiskShare,
    ) {
        fun matches(current: Connection.Smb): Boolean =
            spec.host == current.host &&
                spec.port == current.port &&
                spec.share == current.share &&
                spec.username == current.username &&
                spec.domain == current.domain
    }

    private companion object {
        const val CONNECT_ATTEMPTS = 3
        val CONNECT_RETRY_DELAYS_MS = longArrayOf(1_000L, 2_000L)
    }
}
