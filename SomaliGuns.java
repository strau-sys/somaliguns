package com.example.somaliguns;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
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
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.client.event.EntityRenderersEvent;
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
import net.minecraftforge.network.PacketDistributor;
import net.minecraftforge.network.simple.SimpleChannel;
import net.minecraftforge.registries.ForgeRegistries;
import org.joml.Quaternionf;
import org.lwjgl.glfw.GLFW;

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
            new ResourceLocation(MODID, "main"), () -> "3", "3"::equals, "3"::equals);

    // Положение рук каждого игрока (на сервере): x = вбок, y = вверх
    private static final Map<UUID, Vec3> ACTIVE = new HashMap<>();

    // Положение рук всех игроков, которых видит клиент
    private static final Map<UUID, Vec3> VISIBLE = new HashMap<>();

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

    public record PosePacket(float x, float y, int variant) {
        static void encode(PosePacket p, FriendlyByteBuf buf) {
            buf.writeFloat(p.x);
            buf.writeFloat(p.y);
            buf.writeByte(p.variant);
        }

        static PosePacket decode(FriendlyByteBuf buf) {
            return new PosePacket(buf.readFloat(), buf.readFloat(), buf.readByte());
        }

        static void handle(PosePacket p, Supplier<NetworkEvent.Context> ctx) {
            ctx.get().enqueueWork(() -> {
                ServerPlayer player = ctx.get().getSender();
                if (player == null || !Float.isFinite(p.x) || !Float.isFinite(p.y)) return;
                // Ограничиваем значения, чтобы клиент не мог вынести ствол дальше
                Vec3 pose = new Vec3(Mth.clamp(p.x, -1f, 1f), Mth.clamp(p.y, 0f, 1f), Mth.clamp(p.variant, 0, 2));
                if (pose.x == 0 && pose.y == 0) ACTIVE.remove(player.getUUID());
                else ACTIVE.put(player.getUUID(), pose);
                // Сообщаем всем, кто видит этого игрока
                CHANNEL.send(PacketDistributor.TRACKING_ENTITY.with(() -> player),
                        new SyncPacket(player.getUUID(), (float) pose.x, (float) pose.y, (int) pose.z));
            });
            ctx.get().setPacketHandled(true);
        }
    }

    public record SyncPacket(UUID id, float x, float y, int variant) {
        static void encode(SyncPacket p, FriendlyByteBuf buf) {
            buf.writeUUID(p.id);
            buf.writeFloat(p.x);
            buf.writeFloat(p.y);
            buf.writeByte(p.variant);
        }

        static SyncPacket decode(FriendlyByteBuf buf) {
            return new SyncPacket(buf.readUUID(), buf.readFloat(), buf.readFloat(), buf.readByte());
        }

        static void handle(SyncPacket p, Supplier<NetworkEvent.Context> ctx) {
            ctx.get().enqueueWork(() -> VISIBLE.put(p.id, new Vec3(p.x, p.y, p.variant)));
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
            Vec3 pose = ACTIVE.getOrDefault(target.getUUID(), Vec3.ZERO);
            CHANNEL.send(PacketDistributor.PLAYER.with(() -> viewer),
                    new SyncPacket(target.getUUID(), (float) pose.x, (float) pose.y, (int) pose.z));
        }

        @SubscribeEvent
        public static void onBullet(EntityJoinLevelEvent event) {
            if (event.getLevel().isClientSide || event.loadedFromDisk()) return;
            if (!(event.getEntity() instanceof Projectile bullet)) return;
            if (!(bullet.getOwner() instanceof ServerPlayer player)) return;
            Vec3 pose = ACTIVE.get(player.getUUID());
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
        private static int variant;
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
                // Каждое нажатие Alt выбирает другую позу
                variant = (variant + 1 + player.getRandom().nextInt(2)) % 3;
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
            VISIBLE.put(player.getUUID(), new Vec3(x, y, variant));

            if (!holdingGun()) {
                x = 0;
                y = 0;
            } else if (!free) {
                // Alt отпущен: руки плавно возвращаются
                x = Mth.approach(x, 0, 0.25f);
                y = Mth.approach(y, 0, 0.25f);
            }

            if (x != sentX || y != sentY) {
                sentX = x;
                sentY = y;
                CHANNEL.sendToServer(new PosePacket(x, y, variant));
            }
        }

        // Смещаем оружие в виде от первого лица (раньше, чем его нарисует TaCZ)
        @SubscribeEvent(priority = EventPriority.HIGHEST)
        public static void onRenderHand(RenderHandEvent event) {
            if (holdingGun()) {
                event.getPoseStack().translate(x * 0.5, y * 0.35, 0.0);
                // Наклоняем автомат набок в некоторых позах
                if (variant == 2 && (x != 0 || y != 0)) {
                    event.getPoseStack().translate(0.4, -0.4, -0.6);
                    event.getPoseStack().// в центре и слева наклон влево, при уводе вправо переворачиваем
                    float tilt = 35f - 70f * Mth.clamp(x * 3f, 0f, 1f);
                    event.getPoseStack().mulPose(Axis.ZP.rotationDegrees(tilt));
                    event.getPoseStack().translate(-0.4, 0.4, 0.6);
                }
            }
        }

        @SubscribeEvent
        public static void onLeave(ClientPlayerNetworkEvent.LoggingOut event) {
            x = y = sentX = sentY = 0;
            free = false;
            VISIBLE.clear();
        }
    }

    // Модель игрока с позами стрельбы. Руки всегда остаются у плеч.
    private static class SomaliModel extends PlayerModel<AbstractClientPlayer> {
        private boolean posing;
        private float aimPitch, aimYaw, roll; // куда должен смотреть ствол

        SomaliModel(ModelPart root, boolean slim) {
            super(root, slim);
        }

        @Override
        public void setupAnim(AbstractClientPlayer player, float swing, float swingAmount,
                              float age, float headYaw, float headPitch) {
            super.setupAnim(player, swing, swingAmount, age, headYaw, headPitch);
            posing = false;
            Vec3 pose = VISIBLE.get(player.getUUID());
            if (pose == null || (pose.x == 0 && pose.y == 0) || !isTaczGun(player.getMainHandItem())) return;
            posing = true;
            roll = 0;

            int variant = (int) pose.z;
            float aim = -Mth.HALF_PI + head.xRot;
            float turn = head.yRot + (float) pose.x * 0.7f;
            boolean overhead = pose.y > 0.4;

            if (overhead && variant == 0) {          // двумя руками над головой
                arm(rightArm, -2.7f, turn - 0.25f);
                arm(leftArm, -2.7f, turn + 0.5f);
            } else if (overhead && variant == 1) {   // одной рукой над головой
                arm(rightArm, -2.95f, turn);
                arm(leftArm, 0.2f, 0);
            } else if (overhead) {                   // над головой, автомат боком
                arm(rightArm, -2.4f, turn - 0.2f);
                arm(leftArm, -2.2f, turn + 0.6f);
                roll = pose.x > 0.1 ? -Mth.HALF_PI : Mth.HALF_PI;
            } else if (variant == 0) {               // двумя руками из-за угла
                arm(rightArm, aim, turn - 0.1f);
                arm(leftArm, aim, turn + 0.5f);
            } else if (variant == 1) {               // одной вытянутой рукой
                arm(rightArm, aim - 0.2f, turn);
                arm(leftArm, 0.2f, 0);
            } else {                                 // от бедра, автомат боком
                arm(rightArm, -0.7f, turn - 0.1f);
                arm(leftArm, -0.9f, turn + 0.6f);
                roll = pose.x > 0.1 ? -Mth.HALF_PI : Mth.HALF_PI;
            }
            aimPitch = aim;
            aimYaw = head.yRot;
            rightSleeve.copyFrom(rightArm);
            leftSleeve.copyFrom(leftArm);
        }

        private void arm(ModelPart part, float xRot, float yRot) {
            part.xRot = xRot;
            part.yRot = yRot;
            part.zRot = 0;
        }

        // Вызывается перед отрисовкой предмета в руке: выравниваем автомат
        @Override
        public void translateToHand(HumanoidArm arm, PoseStack pose) {
            super.translateToHand(arm, pose);
            if (!posing || arm != HumanoidArm.RIGHT) return;
            pose.translate(0, 0.625, 0);
            // Отменяем весь поворот руки и ставим автомат по направлению взгляда
            Quaternionf fix = new Quaternionf()
                    .rotationZYX(rightArm.zRot, rightArm.yRot, rightArm.xRot)
                    .invert()
                    .mul(new Quaternionf().rotationZYX(0, aimYaw, aimPitch));
            pose.mulPose(fix);
            pose.mulPose(Axis.YP.rotation(roll));
            pose.translate(0, -0.625, 0);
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
