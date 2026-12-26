package com.example.somaliguns;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.EntityModel;
import net.minecraft.client.model.PlayerModel;
import net.minecraft.client.model.geom.ModelLayers;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.entity.LivingEntityRenderer;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.client.event.EntityRenderersEvent;
import net.minecraftforge.client.event.RegisterKeyMappingsEvent;
import net.minecraftforge.client.event.RenderGuiOverlayEvent;
import net.minecraftforge.client.event.RenderHandEvent;
import net.minecraftforge.client.event.ViewportEvent;
import net.minecraftforge.client.gui.overlay.VanillaGuiOverlay;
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

    // ===== Настройки =====
    private static final float MUZZLE_UP = 0.7f;        // вынос вверх, блоков
    private static final float MUZZLE_SIDE = 1.0f;      // вынос вбок, блоков
    private static final float MOUSE_RANGE = 30f;       // градусов мыши до края
    private static final double SPREAD_BASE = 0.035;    // разброс в центре
    private static final double SPREAD_SIDE = 0.05;     // добавка за увод вбок
    private static final double SPREAD_UP = 0.03;       // добавка за подъём
    private static final double SPEED_PENALTY = -0.5;   // -50% к скорости
    private static final int TIRED_FROM = 160;          // дрожь с 8-й секунды
    private static final int TIRED_FULL = 240;          // максимум на 12-й
    private static final float TILT = 30f;              // наклон при полном выносе
    private static final float RECOIL_UP = 0.8f;        // подброс за выстрел, градусов
    private static final float RECOIL_SIDE = 0.4f;      // увод вбок за выстрел, градусов

    private static final UUID SLOW_ID = UUID.fromString("5b0f6c1e-9a4d-4f2b-8c3a-1d2e3f4a5b6c");

    private static final SimpleChannel CHANNEL = NetworkRegistry.newSimpleChannel(
            new ResourceLocation(MODID, "main"), () -> "5", "5"::equals, "5"::equals);

    // Положение оружия игрока
    public record Hold(float x, float y, float climb, float drift, float strength) {
        static final Hold NONE = new Hold(0, 0, 0, 0, 0);

        void write(FriendlyByteBuf buf) {
            buf.writeFloat(x);
            buf.writeFloat(y);
            buf.writeFloat(climb);
            buf.writeFloat(drift);
            buf.writeFloat(strength);
        }

        static Hold read(FriendlyByteBuf buf) {
            return new Hold(buf.readFloat(), buf.readFloat(), buf.readFloat(),
                    buf.readFloat(), buf.readFloat());
        }

        // Сервер не доверяет значениям клиента
        Hold clamped() {
            return new Hold(safe(x, -1, 1), safe(y, 0, 1), safe(climb, -10, 25),
                    safe(drift, -15, 15), safe(strength, 0, 1));
        }

        private static float safe(float v, float min, float max) {
            return Float.isFinite(v) ? Mth.clamp(v, min, max) : 0;
        }
    }

    private static final Map<UUID, Hold> ACTIVE = new HashMap<>();      // сервер
    private static final Map<UUID, Long> LAST_SHOT = new HashMap<>();   // сервер
    private static final Map<UUID, Hold> VISIBLE = new HashMap<>();     // клиент
    private static final Map<UUID, Integer> SHOTS = new HashMap<>();    // клиент

    public SomaliGuns() {
        CHANNEL.registerMessage(0, PosePacket.class,
                PosePacket::encode, PosePacket::decode, PosePacket::handle);
        CHANNEL.registerMessage(1, SyncPacket.class,
                SyncPacket::encode, SyncPacket::decode, SyncPacket::handle);
        CHANNEL.registerMessage(2, ShotPacket.class,
                ShotPacket::encode, ShotPacket::decode, ShotPacket::handle);
    }

    private static boolean isTaczGun(ItemStack stack) {
        ResourceLocation id = ForgeRegistries.ITEMS.getKey(stack.getItem());
        return id != null && id.toString().equals("tacz:modern_kinetic_gun");
    }

    private static boolean isPistol(ItemStack stack) {
        return gunNameHas(stack, "glock", "deagle", "m1911", "b93r", "cz75", "p320");
    }

    // Вес: чем больше, тем медленнее поворот и сильнее дрожь
    private static float weight(ItemStack stack) {
        if (isPistol(stack)) return 0.6f;
        if (gunNameHas(stack, "m249", "rpk", "pkm", "minigun", "m95", "ai_awp", "rpg")) return 1.8f;
        return 1.2f;
    }

    private static boolean gunNameHas(ItemStack stack, String... names) {
        if (stack.getTag() == null) return false;
        String id = stack.getTag().getString("GunId");
        for (String name : names) {
            if (id.contains(name)) return true;
        }
        return false;
    }

    // Наклон автомата в градусах в ту сторону, куда его выносят (плюс = влево)
    private static float tilt(Hold hold, boolean crouching) {
        float side = hold.x();
        // С Shift в центре автомат наклонён вправо
        if (crouching && side > -0.2f) side = Math.max(side, Mth.clamp((side + 0.2f) * 5f, 0f, 1f));
        return -side * TILT * hold.strength();
    }

    // ===== Пакеты =====
    public record PosePacket(Hold hold) {
        static void encode(PosePacket p, FriendlyByteBuf buf) {
            p.hold.write(buf);
        }

        static PosePacket decode(FriendlyByteBuf buf) {
            return new PosePacket(Hold.read(buf));
        }

        static void handle(PosePacket p, Supplier<NetworkEvent.Context> ctx) {
            ctx.get().enqueueWork(() -> {
                ServerPlayer player = ctx.get().getSender();
                if (player == null) return;
                Hold hold = p.hold.clamped();
                if (hold.strength() <= 0) ACTIVE.remove(player.getUUID());
                else ACTIVE.put(player.getUUID(), hold);
                setSlowed(player, hold.strength() > 0.5f);
                CHANNEL.send(PacketDistributor.TRACKING_ENTITY.with(() -> player),
                        new SyncPacket(player.getUUID(), hold));
            });
            ctx.get().setPacketHandled(true);
        }
    }

    public record SyncPacket(UUID id, Hold hold) {
        static void encode(SyncPacket p, FriendlyByteBuf buf) {
            buf.writeUUID(p.id);
            p.hold.write(buf);
        }

        static SyncPacket decode(FriendlyByteBuf buf) {
            return new SyncPacket(buf.readUUID(), Hold.read(buf));
        }

        static void handle(SyncPacket p, Supplier<NetworkEvent.Context> ctx) {
            ctx.get().enqueueWork(() -> VISIBLE.put(p.id, p.hold));
            ctx.get().setPacketHandled(true);
        }
    }

    public record ShotPacket(UUID id) {
        static void encode(ShotPacket p, FriendlyByteBuf buf) {
            buf.writeUUID(p.id);
        }

        static ShotPacket decode(FriendlyByteBuf buf) {
            return new ShotPacket(buf.readUUID());
        }

        static void handle(ShotPacket p, Supplier<NetworkEvent.Context> ctx) {
            ctx.get().enqueueWork(() -> SHOTS.merge(p.id, 1, Integer::sum));
            ctx.get().setPacketHandled(true);
        }
    }

    private static void setSlowed(ServerPlayer player, boolean slowed) {
        AttributeInstance speed = player.getAttribute(Attributes.MOVEMENT_SPEED);
        if (speed == null) return;
        boolean has = speed.getModifier(SLOW_ID) != null;
        if (slowed && !has) {
            speed.addTransientModifier(new AttributeModifier(SLOW_ID, "somaliguns",
                    SPEED_PENALTY, AttributeModifier.Operation.MULTIPLY_TOTAL));
        } else if (!slowed && has) {
            speed.removeModifier(SLOW_ID);
        }
    }

    // ===== Сервер =====
    @Mod.EventBusSubscriber(modid = MODID)
    public static class ServerEvents {
        @SubscribeEvent
        public static void onBullet(EntityJoinLevelEvent event) {
            if (event.getLevel().isClientSide || event.loadedFromDisk()) return;
            if (!(event.getEntity() instanceof Projectile bullet)) return;
            if (!(bullet.getOwner() instanceof ServerPlayer player)) return;
            Hold hold = ACTIVE.get(player.getUUID());
            if (hold == null) return;
            ResourceLocation id = ForgeRegistries.ENTITY_TYPES.getKey(bullet.getType());
            if (id == null || !id.getNamespace().equals("tacz")) return;

            // Дульный срез: смещён от глаз туда же, куда вынесено оружие
            float yaw = player.getYRot() * Mth.DEG_TO_RAD;
            Vec3 right = new Vec3(-Mth.cos(yaw), 0, -Mth.sin(yaw));
            Vec3 from = bullet.position();
            Vec3 to = from.add(right.scale(hold.x() * MUZZLE_SIDE)).add(0, hold.y() * MUZZLE_UP, 0);
            HitResult hit = event.getLevel().clip(new ClipContext(
                    from, to, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, bullet));
            if (hit.getType() == HitResult.Type.MISS) bullet.setPos(to);

            // Пуля летит туда, куда смотрит ствол, плюс разброс
            Vec3 velocity = bullet.getDeltaMovement();
            Vec3 dir = velocity.normalize();
            float pitch = (float) (Math.asin(Mth.clamp(-dir.y, -1.0, 1.0)) * Mth.RAD_TO_DEG);
            float heading = (float) (Math.atan2(-dir.x, dir.z) * Mth.RAD_TO_DEG);
            Vec3 aimed = Vec3.directionFromRotation(pitch - hold.climb(), heading + hold.drift());

            double side = Math.abs(hold.x());
            double spread = (SPREAD_BASE + side * SPREAD_SIDE + hold.y() * SPREAD_UP) * hold.strength();
            RandomSource r = player.getRandom();
            Vec3 result = aimed.add(
                    r.nextGaussian() * spread,
                    r.nextGaussian() * spread * (1 + side),
                    r.nextGaussian() * spread).normalize();
            bullet.setDeltaMovement(result.scale(velocity.length()));

            // Один сигнал отдачи на выстрел (у дробовика пуль много)
            long now = player.level().getGameTime();
            Long last = LAST_SHOT.put(player.getUUID(), now);
            if (last == null || last != now) {
                CHANNEL.send(PacketDistributor.PLAYER.with(() -> player), new ShotPacket(player.getUUID()));
            }
        }

        @SubscribeEvent
        public static void onStartTracking(PlayerEvent.StartTracking event) {
            if (!(event.getTarget() instanceof ServerPlayer target)
                    || !(event.getEntity() instanceof ServerPlayer viewer)) return;
            CHANNEL.send(PacketDistributor.PLAYER.with(() -> viewer), new SyncPacket(
                    target.getUUID(), ACTIVE.getOrDefault(target.getUUID(), Hold.NONE)));
        }

        @SubscribeEvent
        public static void onLogout(PlayerEvent.PlayerLoggedOutEvent event) {
            ACTIVE.remove(event.getEntity().getUUID());
            LAST_SHOT.remove(event.getEntity().getUUID());
            if (event.getEntity() instanceof ServerPlayer player) setSlowed(player, false);
        }
    }

    // ===== Клиент =====
    @Mod.EventBusSubscriber(modid = MODID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.MOD)
    public static class ClientSetup {
        static final KeyMapping FREE = new KeyMapping("Свободные руки (мышь)",
                InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_LEFT_ALT, "Somali Guns");

        @SubscribeEvent
        public static void registerKeys(RegisterKeyMappingsEvent event) {
            event.register(FREE);
        }
    }

    @Mod.EventBusSubscriber(modid = MODID, value = Dist.CLIENT)
    public static class ClientEvents {
        private static boolean free, reloadLock;
        private static float lockYaw, lockPitch;
        private static float targetX, targetY;           // куда тянет мышь
        private static float x, y, strength;             // где руки сейчас (с инерцией)
        private static float kickUp, kickSide;           // отдача
        private static float shake;                      // тряска камеры
        private static int heldTicks;
        private static Hold previous = Hold.NONE, current = Hold.NONE, sent = Hold.NONE;

        private static boolean holdingGun() {
            LocalPlayer player = Minecraft.getInstance().player;
            return player != null && isTaczGun(player.getMainHandItem());
        }

        private static boolean reloadPressed() {
            for (KeyMapping key : Minecraft.getInstance().options.keyMappings) {
                String name = key.getName();
                if (name.contains("tacz") && name.contains("reload") && key.isDown()) return true;
            }
            return false;
        }

        // Мышь двигает оружие, камера стоит
        @SubscribeEvent
        public static void onFrame(TickEvent.RenderTickEvent event) {
            if (event.phase != TickEvent.Phase.START) return;
            Minecraft mc = Minecraft.getInstance();
            LocalPlayer player = mc.player;
            boolean keyDown = ClientSetup.FREE.isDown();
            if (!keyDown) reloadLock = false;
            if (free && reloadPressed()) reloadLock = true;  // перезарядка только с опущенными руками
            if (player == null || mc.screen != null || !holdingGun() || !keyDown || reloadLock) {
                free = false;
                return;
            }
            if (!free) {
                free = true;
                lockYaw = player.getYRot();
                lockPitch = player.getXRot();
                targetX = 0;
                targetY = 0;
                return;
            }
            targetX = Mth.clamp(targetX + Mth.wrapDegrees(player.getYRot() - lockYaw) / MOUSE_RANGE, -1f, 1f);
            targetY = Mth.clamp(targetY - (player.getXRot() - lockPitch) / MOUSE_RANGE, 0f, 1f);
            player.setYRot(lockYaw);
            player.setXRot(lockPitch);
            player.yRotO = lockYaw;
            player.xRotO = lockPitch;
        }

        @SubscribeEvent
        public static void onTick(TickEvent.ClientTickEvent event) {
            if (event.phase != TickEvent.Phase.END || Minecraft.getInstance().isPaused()) return;
            LocalPlayer player = Minecraft.getInstance().player;
            if (player == null) return;
            ItemStack gun = player.getMainHandItem();
            int shots = SHOTS.getOrDefault(player.getUUID(), 0);
            SHOTS.clear();
            previous = current;

            if (!isTaczGun(gun)) {
                x = y = strength = kickUp = kickSide = shake = 0;
                heldTicks = 0;
            } else {
                float weight = weight(gun);
                if (!free) {
                    targetX = 0;
                    targetY = 0;
                }
                // Инерция: тяжёлое оружие догоняет мышь медленнее
                float follow = Mth.clamp(0.4f / weight, 0.1f, 0.8f);
                x += (targetX - x) * follow;
                y += (targetY - y) * follow;
                strength = Mth.approach(strength, free ? 1f : 0f, 0.2f / weight);
                if (strength == 0) x = y = 0;

                if (strength > 0 && shots > 0) {
                    float power = weight < 1 ? 1.3f : weight;
                    kickUp = Math.min(kickUp + RECOIL_UP * power, 20f);
                    kickSide = Mth.clamp(kickSide
                            + (player.getRandom().nextFloat() - 0.35f) * RECOIL_SIDE * 2 * power, -12f, 12f);
                    shake = 1f;
                    // Часть подброса остаётся: ствол надо опускать мышью
                    targetY = Math.min(targetY + 0.03f * power, 1f);
                }
                kickUp *= 0.85f;
                kickSide *= 0.9f;
                shake *= 0.6f;

                // Усталость рук
                if (free) heldTicks = Math.min(heldTicks + 1, TIRED_FULL);
                else heldTicks = Math.max(heldTicks - 3, 0);
                if (player.isSprinting() && strength > 0) player.setSprinting(false);
            }

            float tired = Mth.clamp((heldTicks - TIRED_FROM) / (float) (TIRED_FULL - TIRED_FROM), 0f, 1f);
            float amplitude = tired * weight(gun) * 0.5f;
            float t = player.tickCount;
            float climb = (kickUp + (Mth.sin(t * 0.9f) + Mth.sin(t * 2.3f) * 0.5f) * amplitude) * strength;
            float drift = (kickSide + (Mth.cos(t * 0.7f) + Mth.sin(t * 1.9f) * 0.5f) * amplitude) * strength;

            current = strength == 0 ? Hold.NONE : new Hold(x, y, climb, drift, strength);
            VISIBLE.put(player.getUUID(), current);
            if (!current.equals(sent)) {
                sent = current;
                CHANNEL.sendToServer(new PosePacket(current));
            }
        }

        // Плавное положение между тиками
        private static Hold smooth(float partial) {
            return new Hold(
                    Mth.lerp(partial, previous.x(), current.x()),
                    Mth.lerp(partial, previous.y(), current.y()),
                    Mth.lerp(partial, previous.climb(), current.climb()),
                    Mth.lerp(partial, previous.drift(), current.drift()),
                    Mth.lerp(partial, previous.strength(), current.strength()));
        }

        @SubscribeEvent(priority = EventPriority.HIGHEST)
        public static void onRenderHand(RenderHandEvent event) {
            LocalPlayer player = Minecraft.getInstance().player;
            if (!holdingGun()) return;
            Hold hold = smooth(event.getPartialTick());
            if (hold.strength() <= 0) return;
            PoseStack pose = event.getPoseStack();
            pose.translate(hold.x() * 0.5, hold.y() * 0.35, 0.0);

            // Центр вращения: у пистолета у кисти, у автомата ближе к плечу
            boolean pistol = isPistol(player.getMainHandItem());
            double px = pistol ? 0.4 : 0.35;
            double py = pistol ? -0.4 : -0.45;
            double pz = pistol ? -0.7 : -0.25;
            pose.translate(px, py, pz);
            pose.mulPose(Axis.YP.rotationDegrees(-hold.drift()));
            pose.mulPose(Axis.XP.rotationDegrees(hold.climb()));
            pose.mulPose(Axis.ZP.rotationDegrees(tilt(hold, player.isCrouching())));
            pose.translate(-px, -py, -pz);
        }

        // Лёгкая тряска тела при выстреле
        @SubscribeEvent
        public static void onCamera(ViewportEvent.ComputeCameraAngles event) {
            if (shake < 0.05f) return;
            float wave = Mth.sin((float) (event.getPartialTick() * Math.PI * 2));
            event.setRoll(event.getRoll() + wave * shake * 0.3f);
            event.setPitch(event.getPitch() + wave * shake * 0.1f);
        }

        // Прицел в центре экрана скрыт: стреляем вслепую
        @SubscribeEvent(priority = EventPriority.HIGHEST)
        public static void onCrosshair(RenderGuiOverlayEvent.Pre event) {
            if (current.strength() > 0 && event.getOverlay().id().equals(VanillaGuiOverlay.CROSSHAIR.id())) {
                event.setCanceled(true);
            }
        }

        @SubscribeEvent
        public static void onLeave(ClientPlayerNetworkEvent.LoggingOut event) {
            free = reloadLock = false;
            x = y = strength = kickUp = kickSide = shake = 0;
            heldTicks = 0;
            previous = current = sent = Hold.NONE;
            VISIBLE.clear();
            SHOTS.clear();
        }
    }

    // ===== Модель игрока (вид со стороны) =====
    private static class SomaliModel extends PlayerModel<AbstractClientPlayer> {
        private boolean posing, leftHanded;
        private float aimPitch, aimYaw, roll;

        SomaliModel(ModelPart root, boolean slim) {
            super(root, slim);
        }

        @Override
        public void setupAnim(AbstractClientPlayer player, float swing, float swingAmount,
                              float age, float headYaw, float headPitch) {
            super.setupAnim(player, swing, swingAmount, age, headYaw, headPitch);
            posing = false;
            Hold hold = VISIBLE.get(player.getUUID());
            if (hold == null || hold.strength() <= 0 || !isTaczGun(player.getMainHandItem())) return;
            posing = true;

            float s = hold.strength();
            float aim = -Mth.HALF_PI + head.xRot - hold.climb() * Mth.DEG_TO_RAD;
            float turn = head.yRot + hold.x() * 0.7f + hold.drift() * Mth.DEG_TO_RAD;
            float raised = aim - hold.y() * 1.2f;
            leftHanded = hold.x() < -0.15f;
            blend(rightArm, raised, turn - (leftHanded ? 0.5f : 0.15f), s);
            blend(leftArm, raised, turn + (leftHanded ? 0.15f : 0.5f), s);
            roll = -tilt(hold, player.isCrouching()) * Mth.DEG_TO_RAD;
            aimPitch = aim;
            aimYaw = head.yRot + hold.drift() * Mth.DEG_TO_RAD;
            rightSleeve.copyFrom(rightArm);
            leftSleeve.copyFrom(leftArm);
        }

        private void blend(ModelPart part, float xRot, float yRot, float amount) {
            part.xRot = Mth.lerp(amount, part.xRot, xRot);
            part.yRot = Mth.lerp(amount, part.yRot, yRot);
            part.zRot = Mth.lerp(amount, part.zRot, 0);
        }

        // Ставим автомат по направлению ствола
        @Override
        public void translateToHand(HumanoidArm arm, PoseStack pose) {
            if (!posing || arm != HumanoidArm.RIGHT) {
                super.translateToHand(arm, pose);
                return;
            }
            // Предмет остаётся "правым" для TaCZ, но рисуется у левой кисти
            super.translateToHand(leftHanded ? HumanoidArm.LEFT : HumanoidArm.RIGHT, pose);
            ModelPart holder = leftHanded ? leftArm : rightArm;
            Quaternionf fix = new Quaternionf()
                    .rotationZYX(holder.zRot, holder.yRot, holder.xRot)
                    .invert()
                    .mul(new Quaternionf().rotationZYX(0, aimYaw, aimPitch));
            pose.translate(0, 0.625, 0);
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
