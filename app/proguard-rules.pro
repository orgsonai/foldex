# Add project specific ProGuard rules here.
# By default, the flags in this file are applied to all build variants.
# https://www.guardsquare.com/manual/configuration/usage

# 名前は変えない (使っていないコードを削るだけ)。
# - 落ちたときの記録 (クラッシュログ) をそのまま読める
# - WorkManager のジョブや設定に保存したクラス名・enum 名が版をまたいで変わらない
# - 名前でクラスを探すライブラリの事故を減らす
-dontobfuscate
-keepattributes Signature,InnerClasses,EnclosingMethod,SourceFile,LineNumberTable,Exceptions

# Hilt
-keepattributes *Annotation*
-keepclassmembers class * {
    @javax.inject.Inject <fields>;
    @javax.inject.Inject <init>(...);
}

# ─── 名前でクラスを探す / 自分の中を覗くライブラリは丸ごと残す ───
# R8 が「使われていない」と判断して削ると、その機能を使った瞬間に落ちるため。

# 暗号 (JCA プロバイダはアルゴリズム名からクラス名を引いて生成する)
-keep class org.bouncycastle.** { *; }

# SMB (smbj と、その依存のイベントバス mbassador / ASN.1)
-keep class com.hierynomus.** { *; }
-keep class net.engio.mbassy.** { *; }

# SFTP クライアント (sshj と依存の EdDSA / zlib)
-keep class net.schmizz.** { *; }
-keep class net.i2p.crypto.eddsa.** { *; }
-keep class com.jcraft.jzlib.** { *; }

# SSH / SFTP サーバー (Apache MINA SSHD)
-keep class org.apache.sshd.** { *; }

# FTP サーバー (Apache FtpServer と MINA) / FTP クライアント (commons-net)
-keep class org.apache.ftpserver.** { *; }
-keep class org.apache.mina.** { *; }
-keep class org.apache.commons.net.** { *; }

# ログ (各ライブラリが実装を名前で探す)
-keep class org.slf4j.** { *; }

# 画像編集の推論 (LiteRT / TensorFlow Lite。ネイティブ側から名前で呼ばれる)
-keep class com.google.ai.edge.litert.** { *; }
-keep class org.tensorflow.lite.** { *; }

# 文字コード判定・ZIP・コードエディタ・Markdown
-keep class org.mozilla.universalchardet.** { *; }
-keep class net.lingala.zip4j.** { *; }
-keep class io.github.rosemoe.** { *; }
-keep class io.noties.markwon.** { *; }
-keep class org.commonmark.** { *; }

# ─── Android に無い Java の部品への参照 (PC 用の機能。Android では通らない) ───
# R8 が作った missing_rules.txt をそのまま写したもの。
-dontwarn java.rmi.RemoteException
-dontwarn java.rmi.ServerException
-dontwarn javax.el.BeanELResolver
-dontwarn javax.el.ELContext
-dontwarn javax.el.ELResolver
-dontwarn javax.el.ExpressionFactory
-dontwarn javax.el.FunctionMapper
-dontwarn javax.el.ValueExpression
-dontwarn javax.el.VariableMapper
-dontwarn javax.management.MBeanException
-dontwarn javax.management.ReflectionException
-dontwarn javax.security.auth.callback.NameCallback
-dontwarn javax.security.auth.login.AppConfigurationEntry$LoginModuleControlFlag
-dontwarn javax.security.auth.login.AppConfigurationEntry
-dontwarn javax.security.auth.login.Configuration
-dontwarn javax.security.auth.login.CredentialException
-dontwarn javax.security.auth.login.FailedLoginException
-dontwarn javax.security.auth.login.LoginContext
-dontwarn javax.security.sasl.AuthenticationException
-dontwarn javax.security.sasl.SaslException
-dontwarn kotlin.Cloneable$DefaultImpls
-dontwarn org.apache.tomcat.jni.Error
-dontwarn org.apache.tomcat.jni.File
-dontwarn org.apache.tomcat.jni.Library
-dontwarn org.apache.tomcat.jni.Local
-dontwarn org.apache.tomcat.jni.Pool
-dontwarn org.apache.tomcat.jni.Socket
-dontwarn org.ietf.jgss.GSSContext
-dontwarn org.ietf.jgss.GSSCredential
-dontwarn org.ietf.jgss.GSSException
-dontwarn org.ietf.jgss.GSSManager
-dontwarn org.ietf.jgss.GSSName
-dontwarn org.ietf.jgss.MessageProp
-dontwarn org.ietf.jgss.Oid
-dontwarn org.springframework.beans.factory.FactoryBean
-dontwarn org.springframework.beans.factory.config.BeanDefinition
-dontwarn org.springframework.beans.factory.config.BeanDefinitionHolder
-dontwarn org.springframework.beans.factory.support.AbstractBeanDefinition
-dontwarn org.springframework.beans.factory.support.BeanDefinitionBuilder
-dontwarn org.springframework.beans.factory.support.BeanDefinitionRegistry
-dontwarn org.springframework.beans.factory.support.ManagedMap
-dontwarn org.springframework.beans.factory.xml.AbstractSingleBeanDefinitionParser
-dontwarn org.springframework.beans.factory.xml.BeanDefinitionParser
-dontwarn org.springframework.beans.factory.xml.BeanDefinitionParserDelegate
-dontwarn org.springframework.beans.factory.xml.NamespaceHandlerSupport
-dontwarn org.springframework.beans.factory.xml.ParserContext
-dontwarn org.springframework.beans.factory.xml.XmlReaderContext
-dontwarn org.springframework.context.support.FileSystemXmlApplicationContext
-dontwarn org.springframework.util.StringUtils
-dontwarn org.springframework.util.xml.DomUtils
-dontwarn sun.security.x509.X509Key
