package dev.relaxedac.bukkit.net;

import dev.relaxedac.bukkit.data.RacPlayer;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;

/** Per-connection handler placed right before vanilla's packet handler. Never blocks, never throws. */
public final class RacHandler extends ChannelDuplexHandler {
    public static final String NAME = "relaxedac";
    private final RacPlayer player;

    public RacHandler(RacPlayer player) {
        this.player = player;
    }

    @Override
    public void handlerAdded(ChannelHandlerContext ctx) {
        player.attach(ctx);
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext ctx) {
        try {
            player.detach(ctx);
        } catch (Throwable t) {
            player.plugin().debugError(player.name, t);
        }
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        try {
            player.inbound(ctx, msg);
        } catch (Throwable t) {
            player.plugin().debugError(player.name, t);
            ctx.fireChannelRead(msg);
        }
    }

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
        try {
            player.outbound(ctx, msg, promise);
        } catch (Throwable t) {
            player.plugin().debugError(player.name, t);
            ctx.write(msg, promise);
        }
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        player.close();
        super.channelInactive(ctx);
    }
}
