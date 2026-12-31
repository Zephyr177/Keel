package dev.keel.mc.mixin;

import dev.keel.netty.ConnectionMetrics;
import dev.keel.netty.QuicChannel;
import dev.keel.netty.TcpStream;
import io.netty.channel.Channel;
import net.minecraft.network.Connection;
import net.minecraft.network.CipherDecoder;
import net.minecraft.network.CipherEncoder;
//? if loginoptions {
/*import net.minecraft.util.crypto.CryptException;
import net.minecraft.util.crypto.StreamCryptoUtils;
*///?} else {
import net.minecraft.util.Crypt;
import net.minecraft.util.CryptException;
//?}
import org.spongepowered.asm.mixin.Dynamic;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;

/** Keep the vanilla login ciphers, but apply them to compressed Keel frames. */
@Mixin(Connection.class)
abstract class ConnectionEncryptionMixin {
    @Shadow private Channel channel;
    //? if <26.2 {
    @Shadow private boolean encrypted;
    //?}

    // Krypton can call twice, run after vanilla, or replace the server's directional
    // setup on 26.4. Only QUIC owns the outer cipher. Keep TCP on Krypton's pipeline.
    @Dynamic("Krypton or Pluto ClientConnectionEncryptionExtension")
    //? if loginoptions {
    /*@Inject(method = "setupEncryption(Ljavax/crypto/SecretKey;Ljavax/crypto/SecretKey;Lnet/minecraft/util/crypto/StreamCryptoUtils$IVPair;)V",
            at = @At("HEAD"), cancellable = true, remap = false, require = 0, expect = 0)
    private void keel$extensionEncryption(SecretKey inbound, SecretKey outbound, StreamCryptoUtils.IVPair ivs,
                                          CallbackInfo ci) throws CryptException {
        if (!(channel instanceof QuicChannel quic) || outbound == null) return;
        if (!quic.encryptionEnabled()) {
            ((Connection) (Object) this).setEncryptionKey(
                    StreamCryptoUtils.getCipher(Cipher.DECRYPT_MODE, inbound, ivs.clientToServer()),
                    StreamCryptoUtils.getCipher(Cipher.ENCRYPT_MODE, outbound, ivs.serverToClient()));
        }
    *///?} else {
    @Inject(method = "setupEncryption(Ljavax/crypto/SecretKey;)V", at = @At("HEAD"),
            cancellable = true, remap = false, require = 0, expect = 0)
    private void keel$extensionEncryption(SecretKey key, CallbackInfo ci) throws CryptException {
        if (!(channel instanceof QuicChannel quic) || key == null) return;
        if (!quic.encryptionEnabled()) {
            ((Connection) (Object) this).setEncryptionKey(Crypt.getCipher(Cipher.DECRYPT_MODE, key),
                    Crypt.getCipher(Cipher.ENCRYPT_MODE, key));
        }
    //?}
        var metrics = ConnectionMetrics.of(channel);
        if (metrics != null) metrics.markExtensionEncryption();
        ci.cancel();
    }

    //? if loginoptions {
    /*// The client enables the two directions on opposite sides of its options acknowledgement.
    @Inject(method = "setInboundEncryptionKey", at = @At("HEAD"), cancellable = true)
    private void keel$decryptFrames(Cipher decrypt, CallbackInfo ci) {
        if (channel instanceof QuicChannel quic) {
            quic.enableInboundEncryption(decrypt);
            ci.cancel();
        } else if (TcpStream.installed(channel)) {
            // Paper may negotiate Keel TCP before this release applies login options.
            channel.pipeline().addBefore("keel_decode", "decrypt", new CipherDecoder(decrypt));
            ci.cancel();
        }
    }

    @Inject(method = "setOutboundEncryptionKey", at = @At("HEAD"), cancellable = true)
    private void keel$encryptFrames(Cipher encrypt, CallbackInfo ci) {
        if (channel instanceof QuicChannel quic) {
            quic.enableOutboundEncryption(encrypt);
            ci.cancel();
        } else if (TcpStream.installed(channel)) {
            channel.pipeline().addBefore("keel_encode", "encrypt", new CipherEncoder(encrypt));
            ci.cancel();
        }
    }
    *///?} else {
    @Inject(method = "setEncryptionKey", at = @At("HEAD"), cancellable = true)
    private void keel$encryptFrames(Cipher decrypt, Cipher encrypt, CallbackInfo ci) {
        if (channel instanceof QuicChannel quic) {
            quic.enableEncryption(decrypt, encrypt);
            //? if <26.2 {
            encrypted = true;
            //?}
            ci.cancel();
        } else if (TcpStream.installed(channel)) {
            // Keep Keel framing inside Minecraft's stream ciphers when a server negotiates
            // the TCP upgrade before sending its encryption transition.
            channel.pipeline().addBefore("keel_decode", "decrypt", new CipherDecoder(decrypt));
            channel.pipeline().addBefore("keel_encode", "encrypt", new CipherEncoder(encrypt));
            //? if <26.2 {
            encrypted = true;
            //?}
            ci.cancel();
        }
    }
    //?}
}
