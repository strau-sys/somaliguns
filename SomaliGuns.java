package com.example.somaliguns;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.client.event.RegisterKeyMappingsEvent;
import net.minecraftforge.client.event.RenderHandEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.EntityJoinLevelEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.network.NetworkEvent;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.simple.SimpleChannel;
import net.minecraftforge.registries.ForgeRegistries;
import org.lwjgl.glfw.GLFW;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

@Mod(SomaliGuns.MODID)
public class SomaliGuns {
    public static final String MODID = "somaliguns";

    // Настройки
    private static final double SPREAD = 0.12;     // разброс: больше = хуже точность
    private static final double MUZZLE_UP = 0.7;   // максимальный вынос вверх, в блоках
    private static final double MUZZLE_SIDE = 1.0; // максимальный вынос вбок, в блоках
    private static final float MOUSE_RANGE = 30f;  // градусов движения мыши до крайнего положения

    private static final SimpleChannel CHANNEL = NetworkRegistry.newSimpleChannel(
            new ResourceLocation(MODID, "main"), () -> "1", "1"::equals, "1"::equals);

    // Положение рук каждого игрока (на сервере): x = вбок, y = вверх
    private static final Map<UUID, Vec2> ACTIVE = new HashMap<>();

    public SomaliGuns() {
        CHANNEL.registerMessage(0, PosePacket.class,
                PosePacket::encode, PosePacket::decode, PosePacket::handle);
    }

    private static boolean isTaczGun(ItemStack stack) {
        ResourceLocation id = ForgeRegistries.ITEMS.getKey(stack.getItem());
        return id != null && id.toString().equals("tacz:modern_kinetic_gun");
    }

    public record PosePacket(float x, float y) {
        static void encode(PosePacket p, FriendlyByteBuf buf) {
            buf.writeFloat(p.x);
            buf.writeFloat(p.y);
        }

        static PosePacket decode(FriendlyByteBuf buf) {
            return new PosePacket(buf.readFloat(), buf.readFloat());
        }

        static void handle(PosePacket p, Supplier<NetworkEvent.Context> ctx) {
            ctx.get().enqueueWork(() -> {
                ServerPlayer player = ctx.get().getSender();
                if (player == null || !Float.isFinite(p.x) || !Float.isFinite(p.y)) return;
                // Ограничиваем значения, чтобы клиент не мог вынести ствол дальше
                Vec2 pose = new Vec2(Mth.clamp(p.x, -1f, 1f), Mth.clamp(p.y, 0f, 1f));
                if (pose.x == 0 && pose.y == 0) ACTIVE.remove(player.getUUID());
                else ACTIVE.put(player.getUUID(), pose);
            });
            ctx.get().setPacketHandled(true);
        }
    }

    @Mod.EventBusSubscriber(modid = MODID)
    public static class ServerEvents {
        @SubscribeEvent
        public static void onBullet(EntityJoinLevelEvent event) {
            if (event.getLevel().isClientSide || event.loadedFromDisk()) return;
            if (!(event.getEntity() instanceof Projectile bullet)) return;
            if (!(bullet.getOwner() instanceof ServerPlayer player)) return;
            Vec2 pose = ACTIVE.get(player.getUUID());
            if (pose == null) return;

            ResourceLocation id = ForgeRegistries.ENTITY_TYPES.getKey(bullet.getType());
            if (id == null || !id.getNamespace().equals("tacz")) return;

            // Выносим точку вылета, если путь к ней не перекрыт блоком
            float yaw = player.getYRot() * Mth.DEG_TO_RAD;
            Vec3 right = new Vec3(-Mth.cos(yaw), 0, -Mth.sin(yaw));
            Vec3 from = bullet.position();
            Vec3 to = from.add(right.scale(pose.x * MUZZLE_SIDE)).add(0, pose.y * MUZZLE_UP, 0);
            HitResult hit = event.getLevel().clip(new ClipContext(
                    from, to, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, bullet));
            if (hit.getType() == HitResult.Type.MISS) bullet.setPos(to);

            // Разброс, скорость пули не меняется
            Vec3 velocity = bullet.getDeltaMovement();
            RandomSource r = player.getRandom();
            Vec3 direction = velocity.normalize().add(
                    r.nextGaussian() * SPREAD,
                    r.nextGaussian() * SPREAD,
                    r.nextGaussian() * SPREAD).normalize();
            bullet.setDeltaMovement(direction.scale(velocity.length()));
        }

        @SubscribeEvent
        public static void onLogout(PlayerEvent.PlayerLoggedOutEvent event) {
            ACTIVE.remove(event.getEntity().getUUID());
        }
    }

    @Mod.EventBusSubscriber(modid = MODID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.MOD)
    public static class ClientSetup {
        static final KeyMapping UP = key("Руки вверх", GLFW.GLFW_KEY_UP);
        static final KeyMapping LEFT = key("Руки влево", GLFW.GLFW_KEY_LEFT);
        static final KeyMapping RIGHT = key("Руки вправо", GLFW.GLFW_KEY_RIGHT);
        static final KeyMapping FREE = key("Свободные руки (мышь)", GLFW.GLFW_KEY_LEFT_ALT);

        private static KeyMapping key(String name, int code) {
            return new KeyMapping(name, InputConstants.Type.KEYSYM, code, "Somali Guns");
        }

        @SubscribeEvent
        public static void registerKeys(RegisterKeyMappingsEvent event) {
            event.register(UP);
            event.register(LEFT);
            event.register(RIGHT);
            event.register(FREE);
        }
    }

    @Mod.EventBusSubscriber(modid = MODID, value = Dist.CLIENT)
    public static class ClientEvents {
        private static float x, y, sentX, sentY;
        private static boolean free;
        private static float lockYaw, lockPitch;

        private static boolean holdingGun() {
            LocalPlayer player = Minecraft.getInstance().player;
            return player != null && isTaczGun(player.getMainHandItem());
        }

        // Свободный режим: мышь двигает руки, а камера стоит на месте
        @SubscribeEvent
        public static void onFrame(TickEvent.RenderTickEvent event) {
            if (event.phase != TickEvent.Phase.START) return;
            Minecraft mc = Minecraft.getInstance();
            LocalPlayer player = mc.player;
            if (player == null || mc.screen != null || !holdingGun() || !ClientSetup.FREE.isDown()) {
                free = false;
                return;
            }
            if (!free) {
                free = true;
                lockYaw = player.getYRot();
                lockPitch = player.getXRot();
                return;
            }
            x = Mth.clamp(x + Mth.wrapDegrees(player.getYRot() - lockYaw) / MOUSE_RANGE, -1f, 1f);
            y = Mth.clamp(y - (player.getXRot() - lockPitch) / MOUSE_RANGE, 0f, 1f);
            player.setYRot(lockYaw);
            player.setXRot(lockPitch);
            player.yRotO = lockYaw;
            player.xRotO = lockPitch;
        }

        @SubscribeEvent
        public static void onTick(TickEvent.ClientTickEvent event) {
            if (event.phase != TickEvent.Phase.END) return;
            if (Minecraft.getInstance().player == null) return;

            if (!holdingGun()) {
                x = 0;
                y = 0;
            } else if (!free) {
                // Стрелочки: держишь — руки вынесены, отпустил — вернулись
                float targetX = (ClientSetup.RIGHT.isDown() ? 1 : 0) - (ClientSetup.LEFT.isDown() ? 1 : 0);
                float targetY = ClientSetup.UP.isDown() ? 1 : 0;
                x = Mth.approach(x, targetX, 0.25f);
                y = Mth.approach(y, targetY, 0.25f);
            }

            if (x != sentX || y != sentY) {
                sentX = x;
                sentY = y;
                CHANNEL.sendToServer(new PosePacket(x, y));
            }
        }

        // Смещаем оружие в виде от первого лица (раньше, чем его нарисует TaCZ)
        @SubscribeEvent(priority = EventPriority.HIGHEST)
        public static void onRenderHand(RenderHandEvent event) {
            if (holdingGun()) {
                event.getPoseStack().translate(x * 0.5, y * 0.35, 0.0);
            }
        }

        @SubscribeEvent
        public static void onLeave(ClientPlayerNetworkEvent.LoggingOut event) {
            x = y = sentX = sentY = 0;
            free = false;
        }
    }
}
