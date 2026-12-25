package com.example.somaliguns;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.model.EntityModel;
import net.minecraft.client.model.PlayerModel;
import net.minecraft.client.model.geom.ModelLayers;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.client.renderer.entity.LivingEntityRenderer;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.client.event.EntityRenderersEvent;
import net.minecraftforge.client.event.RegisterKeyMappingsEvent;
import net.minecraftforge.client.event.RenderGuiEvent;
import net.minecraftforge.client.event.RenderHandEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.EntityJoinLevelEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.network.NetworkEvent;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.PacketDistributor;
import net.minecraftforge.network.simple.SimpleChannel;
import net.minecraftforge.registries.ForgeRegistries;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL11;

import java.lang.reflect.Field;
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
            new ResourceLocation(MODID, "main"), () -> "2", "2"::equals, "2"::equals);

    // Положение рук каждого игрока (на сервере): x = вбок, y = вверх
    private static final Map<UUID, Vec2> ACTIVE = new HashMap<>();

    // Положение рук всех игроков, которых видит клиент
    private static final Map<UUID, Vec2> VISIBLE = new HashMap<>();

    public SomaliGuns() {
        CHANNEL.registerMessage(1, SyncPacket.class,
                SyncPacket::encode, SyncPacket::decode, SyncPacket::handle);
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
                // Сообщаем всем, кто видит этого игрока
                CHANNEL.send(PacketDistributor.TRACKING_ENTITY.with(() -> player),
                        new SyncPacket(player.getUUID(), pose.x, pose.y));
            });
            ctx.get().setPacketHandled(true);
        }
    }

    public record SyncPacket(UUID id, float x, float y) {
        static void encode(SyncPacket p, FriendlyByteBuf buf) {
            buf.writeUUID(p.id);
            buf.writeFloat(p.x);
            buf.writeFloat(p.y);
        }

        static SyncPacket decode(FriendlyByteBuf buf) {
            return new SyncPacket(buf.readUUID(), buf.readFloat(), buf.readFloat());
        }

        static void handle(SyncPacket p, Supplier<NetworkEvent.Context> ctx) {
            ctx.get().enqueueWork(() -> VISIBLE.put(p.id, new Vec2(p.x, p.y)));
            ctx.get().setPacketHandled(true);
        }
    }

    @Mod.EventBusSubscriber(modid = MODID)
    public static class ServerEvents {
        // Игрок появился в поле зрения: передаём его текущую позу
        @SubscribeEvent
        public static void onStartTracking(PlayerEvent.StartTracking event) {
            if (!(event.getTarget() instanceof ServerPlayer target)
                    || !(event.getEntity() instanceof ServerPlayer viewer)) return;
            Vec2 pose = ACTIVE.getOrDefault(target.getUUID(), Vec2.ZERO);
            CHANNEL.send(PacketDistributor.PLAYER.with(() -> viewer),
                    new SyncPacket(target.getUUID(), pose.x, pose.y));
        }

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
        static final KeyMapping FREE = key("Свободные руки (мышь)", GLFW.GLFW_KEY_LEFT_ALT);

        private static KeyMapping key(String name, int code) {
            return new KeyMapping(name, InputConstants.Type.KEYSYM, code, "Somali Guns");
        }

        @SubscribeEvent
        public static void registerKeys(RegisterKeyMappingsEvent event) {
            event.register(FREE);
        }
    }

    @Mod.EventBusSubscriber(modid = MODID, value = Dist.CLIENT)
    public static class ClientEvents {
        private static float x, y, sentX, sentY;
        private static boolean free;
        private static float lockYaw, lockPitch;

        private static final Map<UUID, HumanoidArm> SWAPPED = new HashMap<>();

        private static void updateHands() {
            for (AbstractClientPlayer p : Minecraft.getInstance().level.players()) {
                Vec2 pose = VISIBLE.get(p.getUUID());
                boolean left = pose != null && pose.x < -0.15f && isTaczGun(p.getMainHandItem());
                if (left) {
                    SWAPPED.putIfAbsent(p.getUUID(), p.getMainArm());
                    p.setMainArm(HumanoidArm.LEFT);
                } else if (SWAPPED.containsKey(p.getUUID())) {
                    p.setMainArm(SWAPPED.remove(p.getUUID()));
                }
            }
        }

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
            LocalPlayer player = Minecraft.getInstance().player;
            if (player == null) return;
            VISIBLE.put(player.getUUID(), new Vec2(x, y));

            if (!holdingGun()) {
                x = 0;
                y = 0;
            } else if (!free) {
                // Alt отпущен: руки плавно возвращаются
                x = Mth.approach(x, 0, 0.25f);
                y = Mth.approach(y, 0, 0.25f);
            }

            updateHands();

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
                event.getPoseStack().translate(x * 0.22, y * 0.12, 0.0);
                if (x < -0.15f) {
                    event.getPoseStack().scale(-1f, 1f, 1f);
                    // При отражении грани выворачиваются, поэтому меняем направление обхода
                    GL11.glFrontFace(GL11.GL_CW);
                }
            }
        }

        // Возвращаем обычные настройки до отрисовки интерфейса
        @SubscribeEvent
        public static void beforeGui(RenderGuiEvent.Pre event) {
            GL11.glFrontFace(GL11.GL_CCW);
        }

        @SubscribeEvent
        public static void afterFrame(TickEvent.RenderTickEvent event) {
            if (event.phase == TickEvent.Phase.END) GL11.glFrontFace(GL11.GL_CCW);
        }

        @SubscribeEvent
        public static void onLeave(ClientPlayerNetworkEvent.LoggingOut event) {
            x = y = sentX = sentY = 0;
            free = false;
            VISIBLE.clear();
            SWAPPED.clear();
        }
    }

    // Модель игрока, у которой руки поднимаются в режиме стрельбы
    private static class SomaliModel extends PlayerModel<AbstractClientPlayer> {
        private float side, up;

        SomaliModel(ModelPart root, boolean slim) {
            super(root, slim);
        }

        @Override
        public void setupAnim(AbstractClientPlayer player, float swing, float swingAmount,
                              float age, float headYaw, float headPitch) {
            super.setupAnim(player, swing, swingAmount, age, headYaw, headPitch);
            side = 0;
            up = 0;
            Vec2 pose = VISIBLE.get(player.getUUID());
            if (pose == null || (pose.x == 0 && pose.y == 0) || !isTaczGun(player.getMainHandItem())) return;

            // Руки смотрят вперёд, чтобы ствол не задирался в небо
            float xRot = -Mth.HALF_PI + head.xRot;
            rightArm.xRot = xRot;
            boolean leftMain = player.getMainArm() == HumanoidArm.LEFT;
            rightArm.yRot = head.yRot + (leftMain ? -0.5f : -0.1f);
            rightArm.zRot = 0;
            leftArm.xRot = xRot;
            leftArm.yRot = head.yRot + (leftMain ? 0.1f : 0.5f);
            leftArm.zRot = 0;

            // Сам вынос: двигаем плечи (в пикселях модели, 16 = 1 блок)
            up = pose.y * 9f;
            side = -pose.x * 8f;
            rightArm.y -= up;
            leftArm.y -= up;
            rightArm.x += side;
            leftArm.x += side;
            rightSleeve.copyFrom(rightArm);
            leftSleeve.copyFrom(leftArm);
        }

        @Override
        public void renderToBuffer(PoseStack pose, VertexConsumer buffer, int light, int overlay,
                                   float r, float g, float b, float a) {
            super.renderToBuffer(pose, buffer, light, overlay, r, g, b, a);
            if (side == 0 && up == 0) return;
            drawBridge(rightArm, rightSleeve, pose, buffer, light, overlay, r, g, b, a);
            drawBridge(leftArm, leftSleeve, pose, buffer, light, overlay, r, g, b, a);
        }

        // Временно превращаем руку в отрезок от настоящего плеча до смещённого
        private void drawBridge(ModelPart arm, ModelPart sleeve, PoseStack pose, VertexConsumer buffer,
                                int light, int overlay, float r, float g, float b, float a) {
            float x = arm.x, y = arm.y, xRot = arm.xRot, yRot = arm.yRot, zRot = arm.zRot;
            arm.x = x - side;
            arm.y = y + up;
            arm.xRot = 0;
            arm.yRot = 0;
            arm.zRot = (float) Mth.atan2(-side, -up);
            arm.yScale = (Mth.sqrt(side * side + up * up) + 2f) / 12f;
            sleeve.copyFrom(arm);
            sleeve.yScale = arm.yScale;
            arm.render(pose, buffer, light, overlay, r, g, b, a);
            sleeve.render(pose, buffer, light, overlay, r, g, b, a);

            arm.x = x;
            arm.y = y;
            arm.xRot = xRot;
            arm.yRot = yRot;
            arm.zRot = zRot;
            arm.yScale = 1f;
            sleeve.copyFrom(arm);
            sleeve.yScale = 1f;
        }
    }

    @Mod.EventBusSubscriber(modid = MODID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.MOD)
    public static class ModelSetup {
        @SubscribeEvent
        public static void replaceModels(EntityRenderersEvent.AddLayers event) {
            for (String skin : event.getSkins()) {
                Object renderer = event.getSkin(skin);
                if (renderer == null) continue;
                boolean slim = skin.equals("slim");
                SomaliModel model = new SomaliModel(event.getEntityModels().bakeLayer(
                        slim ? ModelLayers.PLAYER_SLIM : ModelLayers.PLAYER), slim);
                // Ищем поле модели по типу, чтобы не зависеть от обфусцированных имён
                for (Field field : LivingEntityRenderer.class.getDeclaredFields()) {
                    if (field.getType() != EntityModel.class) continue;
                    try {
                        field.setAccessible(true);
                        field.set(renderer, model);
                    } catch (ReflectiveOperationException e) {
                        throw new IllegalStateException("Somali Guns: не удалось заменить модель", e);
                    }
                }
            }
        }
    }
}
