// SPDX-License-Identifier: MIT
// Copyright (c) 2026 Zero to Ship

package com.zerotoship.foldex.storage.smb.internal

import com.hierynomus.protocol.commons.Factory
import com.hierynomus.smbj.auth.AuthenticateResponse
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.auth.Authenticator
import com.hierynomus.smbj.auth.NtlmAuthenticator
import com.hierynomus.smbj.connection.ConnectionContext
import com.hierynomus.spnego.NegTokenTarg

/**
 * 匿名アクセスでもセッション鍵を渡す NTLM 認証。
 *
 * smbj は匿名のとき鍵を渡さない。サーバーが応答に「匿名」の印 (IS_NULL) を付ければ鍵を使わずに済むが、
 * Samba は印を付けずに許可するので、SMB 3 の署名鍵を作るところで null を参照して接続できなかった。
 * 匿名の鍵は 16 バイトのゼロ ([MS-NLMP] 3.3.2) なので、それを渡す。匿名以外は smbj のまま。
 */
internal class AnonymousKeyNtlmAuthenticator : NtlmAuthenticator() {

    override fun authenticate(
        context: AuthenticationContext,
        gssToken: ByteArray?,
        connectionContext: ConnectionContext?,
    ): AuthenticateResponse? {
        val response: AuthenticateResponse? = super.authenticate(context, gssToken, connectionContext)
        // 鍵が決まるのは、最初の申し出 (NegTokenInit) ではなく、サーバーへの返答 (NegTokenTarg) のとき。
        if (context.isAnonymous && response != null && response.negToken is NegTokenTarg && response.sessionKey == null) {
            response.sessionKey = ByteArray(SESSION_KEY_BYTES)
        }
        return response
    }

    class NamedFactory : Factory.Named<Authenticator> {
        private val ntlm = NtlmAuthenticator.Factory()
        override fun getName(): String = ntlm.name
        override fun create(): Authenticator = AnonymousKeyNtlmAuthenticator()
    }

    private companion object {
        const val SESSION_KEY_BYTES = 16
    }
}
