package dev.keel.paper;

import dev.keel.netty.QuicChannel;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelPipeline;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

/**
 * Keeps Minecraft's login ciphers and compression handlers at the correct side of Keel's
 * framing. Only {@code Connection.channel} uses the proxy; all other Netty operations are
 * delegated to the real channel.
 */
final class PaperPipelineProxy {
    private PaperPipelineProxy() {
    }

    static Channel wrap(Channel real, QuicChannel quic) {
        PipelineHolder holder = new PipelineHolder(real, quic);
        ChannelPipeline pipeline = (ChannelPipeline) Proxy.newProxyInstance(
                PaperPipelineProxy.class.getClassLoader(), new Class<?>[]{ChannelPipeline.class}, holder);
        holder.proxy = pipeline;
        return (Channel) Proxy.newProxyInstance(
                PaperPipelineProxy.class.getClassLoader(), new Class<?>[]{Channel.class},
                new ChannelHandlerImpl(real, pipeline));
    }

    private static final class PipelineHolder implements InvocationHandler {
        final ChannelPipeline real;
        final QuicChannel quic;
        ChannelPipeline proxy;

        PipelineHolder(Channel channel, QuicChannel quic) {
            this.real = channel.pipeline();
            this.quic = quic;
        }

        @Override
        public Object invoke(Object self, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            if (method.getDeclaringClass() == Object.class) {
                switch (name) {
                    case "equals": return self == args[0] || real == args[0];
                    case "hashCode": return System.identityHashCode(self);
                    case "toString": return "KeelPipelineProxy(" + real + ")";
                    default: return method.invoke(this, args);
                }
            }
            if (name.equals("addBefore") && args != null && args.length == 3
                    && args[0] instanceof String && args[1] instanceof String && args[2] instanceof ChannelHandler) {
                String base = (String) args[0];
                String handlerName = (String) args[1];
                ChannelHandler handler = (ChannelHandler) args[2];
                if ("decrypt".equals(handlerName) && "splitter".equals(base)) {
                    if (quic != null) {
                        quic.enableInboundEncryption(PaperCipher.of(handler));
                        return proxy;
                    }
                    if (real.get("keel_decode") != null) {
                        real.addBefore("keel_decode", handlerName, handler);
                        return proxy;
                    }
                } else if ("encrypt".equals(handlerName) && "prepender".equals(base)) {
                    if (quic != null) {
                        quic.enableOutboundEncryption(PaperCipher.of(handler));
                        return proxy;
                    }
                    if (real.get("keel_encode") != null) {
                        real.addBefore("keel_encode", handlerName, handler);
                        return proxy;
                    }
                }
            }
            if (name.equals("addAfter") && args != null && args.length == 3
                    && args[0] instanceof String && args[1] instanceof String) {
                String handlerName = (String) args[1];
                if ("decompress".equals(handlerName) || "compress".equals(handlerName)) {
                    // Keel frames carry their own stream codec; vanilla zlib would double-encode.
                    return proxy;
                }
            }
            if (name.equals("fireUserEventTriggered") && args != null && args.length == 1
                    && args[0] instanceof Enum<?> && ((Enum<?>) args[0]).name().startsWith("COMPRESSION")) {
                // Do not notify Paper's compression listeners on a Keel-managed channel.
                return proxy;
            }
            Object result;
            try {
                result = method.invoke(real, args);
            } catch (InvocationTargetException error) {
                throw error.getCause();
            }
            if (result == real && method.getReturnType() == ChannelPipeline.class) {
                return proxy;
            }
            return result;
        }
    }

    private static final class ChannelHandlerImpl implements InvocationHandler {
        final Channel real;
        final ChannelPipeline pipeline;

        ChannelHandlerImpl(Channel real, ChannelPipeline pipeline) {
            this.real = real;
            this.pipeline = pipeline;
        }

        @Override
        public Object invoke(Object self, Method method, Object[] args) throws Throwable {
            if (method.getDeclaringClass() == Object.class) {
                switch (method.getName()) {
                    case "equals": return self == args[0] || real == args[0];
                    case "hashCode": return System.identityHashCode(self);
                    case "toString": return real.toString();
                    default: return method.invoke(this, args);
                }
            }
            if (method.getName().equals("pipeline") && (args == null || args.length == 0)) {
                return pipeline;
            }
            try {
                return method.invoke(real, args);
            } catch (InvocationTargetException error) {
                throw error.getCause();
            }
        }
    }
}
