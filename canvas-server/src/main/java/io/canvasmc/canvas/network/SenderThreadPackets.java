package io.canvasmc.canvas.network;

import com.mojang.logging.LogUtils;
import io.netty.channel.Channel;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.network.protocol.BundlePacket;
import net.minecraft.network.protocol.Packet;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * Packets that a plugin has to see on the thread which sends them.
 * <p>
 * ProtocolLib wraps the channel and looks for the packet in every task that is given to the event loop, so the listeners which need a tick thread are
 * called by the sender, and the packet keeps its place. It cannot look into a task that writes several packets. It finds them when they are written, on the
 * event loop, and passes the ones with such a listener to the global region, which sends them a tick later, behind everything else. The login packet or the
 * one for a change of the world must not come late, so packets of these types are submitted alone.
 */
public final class SenderThreadPackets {

    private static final Logger LOGGER = LogUtils.getClassLogger();
    private static final String PROTOCOL_LIB = "com.comphenix.protocol.";

    private static volatile @Nullable Listeners listeners;

    private SenderThreadPackets() {
    }

    /**
     * @param channel the channel of the connection, wrapped by a plugin
     */
    public static boolean contains(final Channel channel, final Packet<?> packet) {
        final Class<?> type = channel.getClass();
        Listeners listeners = SenderThreadPackets.listeners;
        if (listeners == null || listeners.wrapper != type) {
            if (!type.getName().startsWith(PROTOCOL_LIB)) {
                return false;
            }
            SenderThreadPackets.listeners = listeners = Listeners.find(channel);
        }
        return listeners.contains(packet);
    }

    /** Whether this is the case for any connection with a wrapped channel. */
    public static boolean contains(final Packet<?> packet) {
        final Listeners listeners = SenderThreadPackets.listeners;
        return listeners != null && listeners.contains(packet);
    }

    private static final class Listeners {
        private final Class<?> wrapper;
        private final @Nullable MethodHandle hasListener; // (Object packetType) -> boolean, null: unknown
        private final @Nullable MethodHandle getType; // (Object protocol, Class packet) -> Object
        private final Object[] protocols;
        private final ClassValue<Object[]> types = new ClassValue<>() {
            @Override
            protected Object[] computeValue(final Class<?> packet) {
                final List<Object> ret = new ArrayList<>(2);
                for (final Object protocol : Listeners.this.protocols) {
                    try {
                        final Object type = (Object)Listeners.this.getType.invokeExact(protocol, packet);
                        if (type != null && !ret.contains(type)) {
                            ret.add(type);
                        }
                    } catch (final Throwable ex) {
                        LOGGER.debug("No packet type for {}", packet, ex);
                    }
                }
                return ret.toArray();
            }
        };

        private Listeners(final Class<?> wrapper, final @Nullable MethodHandle hasListener, final @Nullable MethodHandle getType, final Object[] protocols) {
            this.wrapper = wrapper;
            this.hasListener = hasListener;
            this.getType = getType;
            this.protocols = protocols;
        }

        private static Listeners find(final Channel channel) {
            final Class<?> wrapper = channel.getClass();
            try {
                final ClassLoader loader = wrapper.getClassLoader();
                final Class<?> manager = Class.forName(PROTOCOL_LIB + "injector.ListenerManager", true, loader);
                final Class<?> type = Class.forName(PROTOCOL_LIB + "PacketType", true, loader);
                final Class<?> protocol = Class.forName(PROTOCOL_LIB + "PacketType$Protocol", true, loader);
                final Class<?> registry = Class.forName(PROTOCOL_LIB + "injector.packet.PacketRegistry", true, loader);
                final Object injector = read(channel, "injector");
                final Object listeners = manager.cast(read(injector, "listenerManager"));
                final MethodHandles.Lookup lookup = MethodHandles.publicLookup();
                return new Listeners(
                    wrapper,
                    lookup.findVirtual(manager, "hasMainThreadListener", MethodType.methodType(boolean.class, type)).bindTo(listeners)
                        .asType(MethodType.methodType(boolean.class, Object.class)),
                    lookup.findStatic(registry, "getPacketType", MethodType.methodType(type, protocol, Class.class))
                        .asType(MethodType.methodType(Object.class, Object.class, Class.class)),
                    protocol.getEnumConstants()
                );
            } catch (final ReflectiveOperationException | RuntimeException | LinkageError ex) {
                LOGGER.warn("Unknown version of ProtocolLib, every packet is submitted alone", ex);
                return new Listeners(wrapper, null, null, new Object[0]);
            }
        }

        private static Object read(final Object object, final String name) throws ReflectiveOperationException {
            final Field field = object.getClass().getDeclaredField(name);
            field.setAccessible(true);
            return field.get(object);
        }

        private boolean contains(final Packet<?> packet) {
            if (this.hasListener == null) {
                return true;
            }
            if (this.contains(packet.getClass())) {
                return true;
            }
            if (packet instanceof final BundlePacket<?> bundle) {
                for (final Packet<?> part : bundle.subPackets()) {
                    if (this.contains(part.getClass())) {
                        return true;
                    }
                }
            }
            return false;
        }

        private boolean contains(final Class<?> packet) {
            try {
                for (final Object type : this.types.get(packet)) {
                    if ((boolean)this.hasListener.invokeExact(type)) {
                        return true;
                    }
                }
                return false;
            } catch (final Throwable ex) {
                return true;
            }
        }
    }
}
