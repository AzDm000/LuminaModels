package com.lumina.models.mixin;

import com.lumina.models.client.ClientPingBridge;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 拦截 Figura 0.1.6 的 NetworkStuff.sendPing(int id, boolean sync, byte[] data)，
 * 将离线服下本机的 pings.* 状态与动作转发至 LuminaModels 服务端。
 */
@Pseudo
@Mixin(targets = "org.figuramc.figura.backend2.NetworkStuff", remap = false)
public abstract class FiguraNetworkStuffMixin {
    @Inject(method = "sendPing(IZ[B)V", at = @At("HEAD"), remap = false, require = 0)
    private static void lumina$onSendPing(int id, boolean sync, byte[] data, CallbackInfo ci) {
        ClientPingBridge.onLocalPingSent(id, data);
    }
}
