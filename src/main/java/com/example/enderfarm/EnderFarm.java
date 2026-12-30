package com.example.enderfarm;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.argument;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.literal;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.block.AnvilBlock;
import java.util.function.Predicate;
import net.minecraft.block.ChestBlock;
import net.minecraft.block.enums.ChestType;
import net.minecraft.block.BarrelBlock;
import net.minecraft.block.Block;
import net.minecraft.block.ShulkerBoxBlock;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.ItemEnchantmentsComponent;
import net.minecraft.enchantment.Enchantment;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.entity.mob.EndermanEntity;
import net.minecraft.item.*;
import net.minecraft.registry.entry.RegistryEntry;
import net.minecraft.registry.tag.EnchantmentTags;
import net.minecraft.screen.*;
import net.minecraft.screen.slot.Slot;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.world.RaycastContext;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.lwjgl.glfw.GLFW;

import java.io.*;
import java.nio.file.*;
import java.util.*;

public class EnderFarm implements ClientModInitializer {
    // Cấu hình (config/enderfarm.properties)
    private int sellAt = 128;
    private String sellCommand = "sell";
    private int delay = 5;

    private KeyBinding farmKey, enchantKey;
    private boolean farming, enchanting;
    private int wait, timeout, sellCooldown, walkTicks;

    private Vec3d home; // chỗ đứng farm
    private boolean returning;

    private final List<ItemStack> made = new ArrayList<>(); // đồ mod đã ép
    private boolean storing;
    private boolean ahFull, fetching; // AH hết slot / đang lấy đồ từ barrel ra bán
    private final List<ItemStack> parked = new ArrayList<>(); // đồ gửi tạm trong barrel
    private String buyWord = "của bạn với giá";
    private boolean repairing; // đang cầm đồ hỏng tay trái chờ Mending sửa
    private int repairSlot;
    private int priceUses;                       // còn bán được mấy món bằng giá vừa dò
    private ItemStack priced = ItemStack.EMPTY;  // món đã dò giá
    private int relistMinutes = 5;            // 0 = tắt đăng lại
    private long relistAt;                    // 0 = chưa có gì đang đăng
    private int relistStep, relistTries, relistBefore;
    private final List<ItemStack> relistQueue = new ArrayList<>(); // đã gỡ, chờ đăng lại
    private long priceFloor, autoPrice, priceTime; // tự dò giá: sàn = 0 là tắt
    private String priceQuery = "";
    private int priceStep, priceTries;
    private boolean autoWalk = true; // tự đi tới shulker/đe/barrel
    private boolean sawFull;              // server báo chữ đỏ hết slot
    private int ahWaits, ahFails, ahRetry; // chờ lag, số lần lỗi, hẹn giờ thử lại
    private String gopA = "", gopB = ""; // 2 enchant cần gộp, trống = tắt
    private boolean gopStore;
    private int repairTicks;       // giữ tối thiểu một lúc rồi mới rút về
    private boolean returnOffhand; // còn phải trả đồ từ tay trái về túi
    // Đã xem trong shulker/rương nào có gì
    private final Map<BlockPos, List<ItemStack>> seen = new HashMap<>();
    private BlockPos current;
    // Quy tắc ép: loại giáp -> enchant được phép. Trống = quần + giày, sách gì cũng ép
    private final Map<EquipmentSlot, Set<String>> rules = new EnumMap<>(EquipmentSlot.class);
    private int resumeLevel; // > 0: đang chờ đủ level để ép tiếp

    // Đồ ép xong: barrel hoặc ah
    private String output = "barrel";
    private String ahPrice = "";
    private int ahConfirmSlot = -1;
    private ItemStack done = ItemStack.EMPTY;
    private int ahStep, ahFrom, ahHeld;

    private enum Sell { NONE, OPENING, MOVING }
    private Sell sell = Sell.NONE;

    private ItemStack gear = ItemStack.EMPTY, book = ItemStack.EMPTY;
    private final List<ItemStack[]> failed = new ArrayList<>();

    @Override
    public void onInitializeClient() {
        loadConfig();
        registerCommands();
        farmKey = key("Bật/tắt farm Enderman", GLFW.GLFW_KEY_J);
        enchantKey = key("Bật/tắt ép đồ", GLFW.GLFW_KEY_K);
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
        ClientReceiveMessageEvents.GAME.register((text, overlay) -> {
            String line = text.getString().replaceAll("§.", "").toLowerCase();
            if (plain(line).contains("dang dang ban qua nhieu")) sawFull = true;
            if (!buyWord.isEmpty() && plain(line).contains(plain(buyWord))) startRelistTimer();
            if (ahFull && !buyWord.isEmpty() && plain(line).contains(plain(buyWord))) {
                ahFull = false;
                MinecraftClient mc = MinecraftClient.getInstance();
                if (mc.player != null) msg(mc, "Có người mua, bán tiếp");
            }
        });
        ClientPlayConnectionEvents.DISCONNECT.register((h, mc) -> {
            farming = enchanting = returning = repairing = false;
            repairing = false;
            home = null;
            sell = Sell.NONE;
            release(mc);
        });
    }

    private KeyBinding key(String name, int code) {
        return KeyBindingHelper.registerKeyBinding(new KeyBinding(name, InputUtil.Type.KEYSYM, code, "EnderFarm"));
    }

    private void loadConfig() {
        Path path = FabricLoader.getInstance().getConfigDir().resolve("enderfarm.properties");
        try {
            Properties p = new Properties();
            if (Files.exists(path)) {
                try (Reader r = Files.newBufferedReader(path)) { p.load(r); }
                sellAt = Integer.parseInt(p.getProperty("sellAt", "128").trim());
                sellCommand = p.getProperty("sellCommand", "sell").trim().replaceFirst("^/", "");
                output = p.getProperty("output", "barrel").trim().toLowerCase();
                ahPrice = p.getProperty("ahPrice", "").trim();
                ahConfirmSlot = Integer.parseInt(p.getProperty("ahConfirmSlot", "-1").trim());
                buyWord = p.getProperty("buyWord", buyWord).trim();
                if (buyWord.equals("bought your")) buyWord = "của bạn với giá";
                String[] pair = p.getProperty("gop", "").split(",");
                if (pair.length == 2) setGop(pair[0], pair[1]);
                autoWalk = Boolean.parseBoolean(p.getProperty("di", "true").trim());
                priceFloor = Long.parseLong(p.getProperty("priceFloor", "0").trim());
                priceQuery = p.getProperty("priceQuery", "").trim();
                relistMinutes = Integer.parseInt(p.getProperty("relistMinutes", "5").trim());
                for (String rule : p.getProperty("rules", "").split(";")) {
                    String[] kv = rule.split(":", 2);
                    if (kv.length == 2) addRule(kv[0], kv[1]);
                }
                delay = Math.max(2, Integer.parseInt(p.getProperty("delay", "5").trim()));
            } else {
                Files.writeString(path, "sellAt=128\nsellCommand=sell\ndelay=5\noutput=barrel\nahPrice=\nahConfirmSlot=-1\n");
            }
        } catch (IOException | NumberFormatException e) {
            System.err.println("[EnderFarm] config: " + e);
        }
    }

    private void registerCommands() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, access) -> dispatcher.register(literal("ef")
                .executes(c -> info(c.getSource()))
                .then(literal("ench")
                        .then(literal("clear").executes(c -> { rules.clear(); return save(c.getSource()); }))
                        .then(literal("xoa").executes(c -> { rules.clear(); return save(c.getSource()); }))
                        .then(argument("item", StringArgumentType.word())
                                .then(argument("list", StringArgumentType.greedyString()).executes(c -> {
                                    String item = StringArgumentType.getString(c, "item");
                                    if (!addRule(item, StringArgumentType.getString(c, "list"))) {
                                        c.getSource().sendError(Text.literal("Món đồ phải là: mu, ao, quan, giay"));
                                        return 0;
                                    }
                                    for (String n : plain(StringArgumentType.getString(c, "list")).split("[, ]+"))
                                        if (!n.isBlank() && !ENCH_VI.containsKey(n) && !ENCH_VI.containsValue(n.replace("minecraft:", "")))
                                            c.getSource().sendError(Text.literal("Không biết enchant: " + n));
                                    return save(c.getSource());
                                }))))
                .then(literal("mua").then(argument("text", StringArgumentType.greedyString()).executes(c -> {
                    buyWord = StringArgumentType.getString(c, "text").trim();
                    return save(c.getSource());
                })))
                .then(literal("gop")
                        .then(literal("tat").executes(c -> { gopA = gopB = ""; return save(c.getSource()); }))
                        .then(argument("a", StringArgumentType.word())
                                .then(argument("b", StringArgumentType.word()).executes(c -> {
                                    if (!setGop(StringArgumentType.getString(c, "a"), StringArgumentType.getString(c, "b"))) {
                                        c.getSource().sendError(Text.literal("Sai tên enchant hoặc 2 tên trùng nhau"));
                                        return 0;
                                    }
                                    return save(c.getSource());
                                }))))
                .then(literal("tudi")
                        .then(literal("bat").executes(c -> { autoWalk = true; return save(c.getSource()); }))
                        .then(literal("tat").executes(c -> { autoWalk = false; return save(c.getSource()); })))
                .then(literal("autogia")
                        .then(literal("tat").executes(c -> { priceFloor = 0; autoPrice = 0; return save(c.getSource()); }))
                        .then(argument("san", StringArgumentType.word())
                                .then(argument("ten", StringArgumentType.greedyString()).executes(c -> {
                                    long floor = parsePrice(StringArgumentType.getString(c, "san"));
                                    if (floor <= 0) {
                                        c.getSource().sendError(Text.literal("Giá sàn sai, ví dụ: 900k hoặc 1m"));
                                        return 0;
                                    }
                                    priceFloor = floor;
                                    priceQuery = StringArgumentType.getString(c, "ten").trim();
                                    priceTime = 0;
                                    autoPrice = 0;
                                    return save(c.getSource());
                                }))))
                .then(literal("danglai").then(argument("phut", IntegerArgumentType.integer(0, 1440)).executes(c -> {
                    relistMinutes = IntegerArgumentType.getInteger(c, "phut");
                    return save(c.getSource());
                })))
                .then(literal("barrel").executes(c -> { output = "barrel"; return save(c.getSource()); }))
                .then(literal("ah")
                        .executes(c -> { output = "ah"; return save(c.getSource()); })
                        .then(argument("price", StringArgumentType.word()).executes(c -> {
                            output = "ah";
                            ahPrice = StringArgumentType.getString(c, "price");
                            return save(c.getSource());
                        })))
                .then(literal("confirm").then(argument("slot", IntegerArgumentType.integer(-1, 89)).executes(c -> {
                    ahConfirmSlot = IntegerArgumentType.getInteger(c, "slot");
                    return save(c.getSource());
                })))
                .then(literal("sellat").then(argument("count", IntegerArgumentType.integer(1, 2304)).executes(c -> {
                    sellAt = IntegerArgumentType.getInteger(c, "count");
                    return save(c.getSource());
                })))));
    }

    private static final Map<String, EquipmentSlot> SLOTS = Map.of("helmet", EquipmentSlot.HEAD,
            "chest", EquipmentSlot.CHEST, "legs", EquipmentSlot.LEGS, "boots", EquipmentSlot.FEET);

    private static final Map<String, String> ITEMS_VI = Map.of(
            "mu", "helmet", "ao", "chest", "quan", "legs", "giay", "boots");

    private static final Map<String, String> ENCH_VI = Map.ofEntries(
            Map.entry("baove", "protection"),
            Map.entry("chonglua", "fire_protection"),
            Map.entry("chongno", "blast_protection"),
            Map.entry("chongdan", "projectile_protection"),
            Map.entry("satthuongroi", "feather_falling"),
            Map.entry("chamhong", "unbreaking"),
            Map.entry("suachua", "mending"),
            Map.entry("gai", "thorns"),
            Map.entry("saibuoc", "depth_strider"),
            Map.entry("taobang", "frost_walker"),
            Map.entry("tocdolinhhon", "soul_speed"),
            Map.entry("ronrennhanh", "swift_sneak"),
            Map.entry("thoduoinuoc", "respiration"),
            Map.entry("daoduoinuoc", "aqua_affinity"));

    // bỏ dấu tiếng Việt: "giày" -> "giay"
    private static String plain(String s) {
        return java.text.Normalizer.normalize(s.trim().toLowerCase(), java.text.Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "").replace('đ', 'd');
    }

    private boolean addRule(String item, String list) {
        EquipmentSlot slot = SLOTS.get(ITEMS_VI.getOrDefault(plain(item), plain(item)));
        if (slot == null) return false;
        Set<String> names = new LinkedHashSet<>();
        for (String n : plain(list).split("[, ]+"))
            if (!n.isBlank()) names.add(ENCH_VI.getOrDefault(n, n.replace("minecraft:", "")));
        rules.put(slot, names);
        return true;
    }

    private String rulesText() {
        StringJoiner out = new StringJoiner(";");
        SLOTS.forEach((name, slot) -> {
            if (rules.containsKey(slot)) out.add(name + ":" + String.join(",", rules.get(slot)));
        });
        return out.toString();
    }

    private int info(FabricClientCommandSource src) {
        src.sendFeedback(Text.literal("[EnderFarm] output=" + output + ", giá AH=" + ahPrice
                + ", ô xác nhận=" + ahConfirmSlot + ", bán ngọc khi có " + sellAt + ", tự đi=" + (autoWalk ? "bật" : "tắt") + ", tự dò giá=" + (priceFloor > 0 ? "sàn " + priceFloor + ", tìm " + priceQuery : "tắt") + ", đăng lại sau " + relistMinutes + " phút, chữ báo có người mua=" + buyWord + ", gộp sách=" + (gopA.isEmpty() ? "tắt" : gopA + " + " + gopB) + ", quy tắc ép=" + (rules.isEmpty() ? "quần+giày, mọi sách" : rulesText())));
        return 1;
    }

    private int save(FabricClientCommandSource src) {
        Path path = FabricLoader.getInstance().getConfigDir().resolve("enderfarm.properties");
        try {
            Files.writeString(path, "sellAt=" + sellAt + "\nsellCommand=" + sellCommand + "\ndelay=" + delay
                    + "\noutput=" + output + "\nahPrice=" + ahPrice + "\nahConfirmSlot=" + ahConfirmSlot + "\nrules=" + rulesText() + "\ndi=" + autoWalk + "\npriceFloor=" + priceFloor + "\npriceQuery=" + priceQuery + "\nrelistMinutes=" + relistMinutes + "\nbuyWord=" + buyWord + "\ngop=" + (gopA.isEmpty() ? "" : gopA + "," + gopB) + "\n");
        } catch (IOException e) {
            src.sendError(Text.literal("[EnderFarm] không lưu được config: " + e.getMessage()));
        }
        return info(src);
    }

    private void msg(MinecraftClient mc, String s) {
        mc.player.sendMessage(Text.literal("[EnderFarm] " + s), false);
    }

    private void tick(MinecraftClient mc) {
        if (mc.player == null || mc.world == null || mc.interactionManager == null) return;

        while (farmKey.wasPressed()) {
            farming = !farming;
            if (!farming) { returning = false; release(mc); endRepair(mc); }
            sell = Sell.NONE;
            msg(mc, "Farm: " + (farming ? "BẬT" : "TẮT"));
        }
        while (enchantKey.wasPressed()) {
            enchanting = !enchanting;
            sell = Sell.NONE;
            timeout = 0;
            release(mc);
            failed.clear();
            relistStep = 0;
            priceStep = 0;
            priceTries = 0;
            endRepair(mc);
            ahFull = false;
            fetching = false;
            seen.clear();
            resumeLevel = 0;
            storing = false;
            restore(mc);
            if (enchanting) {
                if (!returning) home = mc.player.getPos();
                returning = false;
            } else {
                returning = home != null;
            }
            msg(mc, "Ép đồ: " + (enchanting ? "BẬT" : "TẮT"));
        }
        if (!mc.player.isAlive()) { farming = enchanting = returning = repairing = false; home = null; release(mc); return; }
        if (sellCooldown > 0) sellCooldown--;
        if (ahRetry > 0 && --ahRetry == 0) ahFull = false;
        if (wait > 0) { wait--; return; }

        if (returnOffhand) {
            returnOffhandTick(mc);
            if (returnOffhand && mc.currentScreen == null) return;
        }
        if (repairing) repairTick(mc);
        else if (enchanting && farming && mc.currentScreen == null && ahStep == 0 && gopA.isEmpty() && startRepair(mc)) return;
        if (enchanting) { enchantTick(mc); return; }
        if (returning) { returnHome(mc); return; }
        if (!farming) return;
        boolean levelOk = resumeLevel > 0 && mc.player.experienceLevel >= resumeLevel;
        boolean canSellParked = relistDue() || output.equals("ah") && !ahFull && !parked.isEmpty();
        if ((levelOk || canSellParked) && !repairing && sell == Sell.NONE && mc.currentScreen == null) {
            msg(mc, levelOk ? "Đủ level, ép tiếp" : "Lấy đồ trong barrel ra bán");
            resumeLevel = 0;
            home = mc.player.getPos();
            timeout = 0;
            walkTicks = 0;
            storing = false;
            seen.clear();
            enchanting = true;
            return;
        }

        if (sell != Sell.NONE) { sellTick(mc); return; }
        if (mc.currentScreen != null) return;

        if (sellCooldown == 0 && countPearls(mc) >= sellAt) {
            mc.player.networkHandler.sendChatCommand(sellCommand);
            sell = Sell.OPENING;
            timeout = 60;
            wait = delay;
            return;
        }
        attack(mc);
    }

    // ===== Đánh Enderman =====
    private void attack(MinecraftClient mc) {
        var p = mc.player;
        if (!(p.getMainHandStack().getItem() instanceof SwordItem)) return;
        if (p.getAttackCooldownProgress(0.5f) < 1.0f) return;
        Vec3d eye = p.getEyePos();
        mc.world.getEntitiesByClass(EndermanEntity.class, p.getBoundingBox().expand(4),
                        e -> e.isAlive() && e.getBoundingBox().squaredMagnitude(eye) <= 9.0 && aimPoint(mc, e) != null)
                .stream()
                .min(Comparator.comparingDouble(p::squaredDistanceTo))
                .ifPresent(e -> {
                    // ngắm vào chân, tránh nhìn vào mắt
                    Vec3d d = aimPoint(mc, e).subtract(eye);
                    p.setYaw((float) Math.toDegrees(Math.atan2(d.z, d.x)) - 90f);
                    p.setPitch((float) -Math.toDegrees(Math.atan2(d.y, Math.hypot(d.x, d.z))));
                    mc.interactionManager.attackEntity(p, e);
                    p.swingHand(Hand.MAIN_HAND);
                });
    }

    // Điểm trên chân/thân không bị block che (Enderman hay bị trần che đầu)
    private Vec3d aimPoint(MinecraftClient mc, EndermanEntity e) {
        Vec3d eye = mc.player.getEyePos();
        for (double y : new double[]{0.5, 1.0, 1.5, 0.15}) {
            Vec3d point = e.getPos().add(0, y, 0);
            if (mc.world.raycast(new RaycastContext(eye, point, RaycastContext.ShapeType.COLLIDER,
                    RaycastContext.FluidHandling.NONE, mc.player)).getType() == HitResult.Type.MISS) return point;
        }
        return null;
    }

    // ===== Bán ngọc =====
    private int countPearls(MinecraftClient mc) {
        int n = 0;
        for (ItemStack s : mc.player.getInventory().main)
            if (s.isOf(Items.ENDER_PEARL)) n += s.getCount();
        return n;
    }

    private void sellTick(MinecraftClient mc) {
        ScreenHandler h = mc.player.currentScreenHandler;
        boolean open = h instanceof GenericContainerScreenHandler;
        if (sell == Sell.OPENING) {
            if (open) { sell = Sell.MOVING; timeout = 100; wait = delay; }
            else if (--timeout <= 0) {
                msg(mc, "Không thấy GUI /" + sellCommand + ", thử lại sau 30s");
                sell = Sell.NONE;
                sellCooldown = 600;
            }
            return;
        }
        if (!open) { sell = Sell.NONE; sellCooldown = 100; return; }
        if (--timeout > 0) {
            for (Slot s : h.slots) {
                if (s.inventory == mc.player.getInventory() && s.getStack().isOf(Items.ENDER_PEARL)) {
                    click(mc, s.id);
                    wait = 2;
                    return;
                }
            }
        }
        mc.player.closeHandledScreen();
        sell = Sell.NONE;
        sellCooldown = 100;
        wait = delay;
    }

    // ===== Ép đồ =====
    private void enchantTick(MinecraftClient mc) {
        // còn đồ đã gỡ thì đăng tiếp
        if (!storing && !fetching && relistStep == 0 && !relistQueue.isEmpty() && mc.currentScreen == null) {
            done = relistQueue.remove(0);
            storing = true;
        }
        if (relistStep == 0 && relistDue() && !storing && !fetching && mc.currentScreen == null) relistStep = 1;
        if (relistStep > 0) { relistTick(mc); return; }
        if (!gopA.isEmpty()) { gopTick(mc); return; }
        ScreenHandler h = mc.player.currentScreenHandler;
        if (storing && output.equals("ah") && !ahFull) { sellAh(mc, h); return; }
        if (fetching && h instanceof GenericContainerScreenHandler barrel) { fetch(mc, barrel); return; }
        if (storing && h instanceof GenericContainerScreenHandler barrel) store(mc, barrel);
        else if (h instanceof ShulkerBoxScreenHandler || (!storing && h instanceof GenericContainerScreenHandler))
            pickFromShulker(mc, h);
        else if (h instanceof AnvilScreenHandler anvil) useAnvil(mc, anvil);
        else if (mc.currentScreen == null) {
            // món đã đủ enchant theo quy tắc thì bán/cất ngay, không đợi hết sách
            if (!storing && !output.equals("keep")) {
                for (ItemStack g : mc.player.getInventory().main) {
                    if (isMade(g) && complete(g)) {
                        storing = true;
                        done = g.copy();
                        return;
                    }
                }
            }
            if (!storing && output.equals("ah") && !ahFull && !parked.isEmpty()) {
                fetching = true;
                openBlock(mc, pos -> mc.world.getBlockState(pos).getBlock() instanceof BarrelBlock, "barrel");
                return;
            }
            fetching = false;
            if (storing) openBlock(mc, pos -> mc.world.getBlockState(pos).getBlock() instanceof BarrelBlock, "barrel");
            else if (findPair(mc.player.getInventory().main))
                openBlock(mc, pos -> mc.world.getBlockState(pos).getBlock() instanceof AnvilBlock, "đe (anvil)");
            else if (hasUnseen(mc) && !findPair(everything(mc)))
                openBlock(mc, pos -> isBox(mc, pos) && !seen.containsKey(pos), "shulker/rương");
            else planNext(mc);
        }
    }

    // ===== Gộp 2 sách rồi cất barrel =====
    private boolean hasExactly(ItemStack s, String... names) {
        if (!s.isOf(Items.ENCHANTED_BOOK)) return false;
        Set<String> have = new HashSet<>();
        for (var e : s.getOrDefault(DataComponentTypes.STORED_ENCHANTMENTS, ItemEnchantmentsComponent.DEFAULT)
                .getEnchantmentEntries())
            e.getKey().getKey().ifPresent(k -> have.add(k.getValue().getPath()));
        return have.equals(new HashSet<>(Arrays.asList(names)));
    }

    private Slot invSlot(MinecraftClient mc, ScreenHandler h, Predicate<ItemStack> match) {
        for (Slot s : h.slots)
            if (s.inventory == mc.player.getInventory() && match.test(s.getStack())) return s;
        return null;
    }

    private void gopTick(MinecraftClient mc) {
        ScreenHandler h = mc.player.currentScreenHandler;
        var inv = mc.player.getInventory();
        Predicate<ItemStack> isA = x -> hasExactly(x, gopA), isB = x -> hasExactly(x, gopB),
                merged = x -> hasExactly(x, gopA, gopB);
        boolean haveA = inv.main.stream().anyMatch(isA), haveB = inv.main.stream().anyMatch(isB);

        if (h instanceof AnvilScreenHandler anvil) { gopAnvil(mc, anvil, isA, isB); return; }

        if (h instanceof GenericContainerScreenHandler && gopStore) {
            timeout = 0;
            Slot s = invSlot(mc, h, merged);
            if (s != null) {
                click(mc, s.id);
                wait = delay;
                if (s.hasStack()) stop(mc, "Barrel đầy");
                return;
            }
            mc.player.closeHandledScreen();
            wait = delay;
            return;
        }

        if (h instanceof ShulkerBoxScreenHandler || h instanceof GenericContainerScreenHandler) {
            timeout = 0;
            for (Slot s : h.slots) {
                if (s.inventory == inv) continue;
                if ((!haveA && isA.test(s.getStack())) || (!haveB && isB.test(s.getStack()))) {
                    if (inv.getEmptySlot() < 0) { stop(mc, "Túi đầy"); return; }
                    click(mc, s.id);
                    wait = 2;
                    return;
                }
            }
            // rương này không còn gì cần lấy
            if (current != null && !(haveA && haveB)) {
                seen.put(current, new ArrayList<>());
                var state = mc.world.getBlockState(current);
                if (state.getBlock() instanceof ChestBlock && state.get(ChestBlock.CHEST_TYPE) != ChestType.SINGLE)
                    seen.put(current.offset(ChestBlock.getFacing(state)), new ArrayList<>());
            }
            mc.player.closeHandledScreen();
            current = null;
            wait = 2;
            return;
        }

        if (mc.currentScreen != null) return;
        gopStore = inv.main.stream().anyMatch(merged);
        if (gopStore) openBlock(mc, pos -> mc.world.getBlockState(pos).getBlock() instanceof BarrelBlock, "barrel");
        else if (haveA && haveB)
            openBlock(mc, pos -> mc.world.getBlockState(pos).getBlock() instanceof AnvilBlock, "đe (anvil)");
        else if (hasUnseen(mc))
            openBlock(mc, pos -> isBox(mc, pos) && !seen.containsKey(pos), "shulker/rương");
        else stop(mc, "Xong, không còn đủ cặp sách để gộp");
    }

    private void gopAnvil(MinecraftClient mc, AnvilScreenHandler h, Predicate<ItemStack> isA, Predicate<ItemStack> isB) {
        timeout = 0;
        var inv = mc.player.getInventory();
        ItemStack a = h.getSlot(0).getStack(), b = h.getSlot(1).getStack();
        wait = 2;
        if (++anvilTries > 30) { closeAnvil(mc); return; }

        if (!h.getCursorStack().isEmpty()) {
            ItemStack cursor = h.getCursorStack();
            int to = -1;
            if (a.isEmpty() && isA.test(cursor)) to = 0;
            else if (b.isEmpty() && isB.test(cursor)) to = 1;
            else for (Slot s : h.slots)
                if (s.inventory == inv && !s.hasStack()) { to = s.id; break; }
            if (to < 0) closeAnvil(mc);
            else pickup(mc, to);
            return;
        }

        if (a.isEmpty() || b.isEmpty()) {
            Slot s = invSlot(mc, h, a.isEmpty() ? isA : isB);
            if (s == null) closeAnvil(mc);
            else toAnvil(mc, s.id);
            return;
        }

        if (h.getSlot(2).getStack().isEmpty()) {
            if (++noOutput >= 6) stop(mc, "Hai cuốn này không gộp được");
        } else if (!mc.player.isCreative() && mc.player.experienceLevel < h.getLevelCost()) {
            int cost = h.getLevelCost();
            anvilTries = 0;
            stop(mc, "Thiếu XP, cần " + cost + " level, đủ sẽ tự làm tiếp");
            resumeLevel = cost;
        } else {
            click(mc, 2);
            anvilTries = 0;
            noOutput = 0;
            seen.clear();
            wait = delay * 2;
        }
    }

    private boolean setGop(String a, String b) {
        String x = ENCH_VI.getOrDefault(plain(a), plain(a)), y = ENCH_VI.getOrDefault(plain(b), plain(b));
        if (x.equals(y) || !ENCH_VI.containsValue(x) || !ENCH_VI.containsValue(y)) return false;
        gopA = x;
        gopB = y;
        return true;
    }

    // ===== Quá lâu không bán được thì gỡ xuống đăng lại =====
    private void startRelistTimer() {
        relistAt = System.currentTimeMillis() + relistMinutes * 60_000L;
    }

    private boolean relistDue() {
        return relistMinutes > 0 && priceFloor > 0 && output.equals("ah")
                && relistAt > 0 && System.currentTimeMillis() >= relistAt;
    }

    private Slot ownButton(MinecraftClient mc, ScreenHandler h) {
        for (Slot s : h.slots)
            if (s.inventory != mc.player.getInventory() && s.getStack().isOf(Items.CHEST)
                    && plain(s.getStack().getName().getString().replaceAll("§.", "")).contains("vat pham cua ban"))
                return s;
        return null;
    }

    private int countDone(MinecraftClient mc) {
        int n = 0;
        for (ItemStack x : mc.player.getInventory().main)
            if (isDone(x)) n++;
        return n;
    }

    private void endRelist(MinecraftClient mc) {
        relistStep = 0;
        if (mc.currentScreen != null) mc.player.closeHandledScreen();
        wait = delay;
    }

    private void relistTick(MinecraftClient mc) {
        ScreenHandler h = mc.player.currentScreenHandler;
        boolean open = h instanceof GenericContainerScreenHandler;
        if (relistStep == 1) {
            if (mc.player.getInventory().getEmptySlot() < 0) { finishRelist(mc); return; }
            mc.player.networkHandler.sendChatCommand("ah");
            relistStep = 2;
            relistTries = 0;
            wait = delay * 6;
            return;
        }
        if (++relistTries > 10) {
            msg(mc, "Không gỡ được đồ trên AH, lát nữa thử lại");
            finishRelist(mc);
            return;
        }
        wait = 10;
        if (relistStep == 2) { // mở "Vật phẩm của bạn"
            Slot chest = open ? ownButton(mc, h) : null;
            if (chest != null) {
                pickup(mc, chest.id);
                relistStep = 3;
                relistTries = 0;
                wait = delay * 4;
            }
        } else if (relistStep == 3) { // bấm đôi giày cuối trong 2 hàng đầu
            if (!open || ownButton(mc, h) != null) return;
            Slot last = null;
            for (Slot s : h.slots)
                if (s.id < 18 && s.inventory != mc.player.getInventory() && s.getStack().getItem() instanceof ArmorItem)
                    last = s;
            if (last == null) { // không còn gì đang đăng
                if (relistQueue.isEmpty()) {
                    relistAt = 0;
                    endRelist(mc);
                } else finishRelist(mc);
                return;
            }
            done = last.getStack().copy();
            relistBefore = countDone(mc);
            pickup(mc, last.id);
            relistStep = 4;
            relistTries = 0;
            wait = delay * 4;
        } else if (countDone(mc) > relistBefore) { // đồ đã về túi
            relistQueue.add(done.copy());
            if (relistQueue.size() < 3) { // gỡ tiếp
                mc.player.closeHandledScreen();
                relistStep = 1;
                wait = delay * 2;
            } else finishRelist(mc);
        }
    }

    // Gỡ xong: dò giá mới rồi đăng lần lượt
    private void finishRelist(MinecraftClient mc) {
        startRelistTimer();
        if (!relistQueue.isEmpty()) {
            msg(mc, "Lâu chưa bán được, đăng lại " + relistQueue.size() + " món giá mới");
            priceTime = 0;
            ahFull = false; // vừa gỡ nên trống slot
        }
        endRelist(mc);
    }

    private boolean isBox(MinecraftClient mc, BlockPos pos) {
        Block b = mc.world.getBlockState(pos).getBlock();
        return b instanceof ShulkerBoxBlock || b instanceof ChestBlock;
    }

    private boolean hasUnseen(MinecraftClient mc) {
        BlockPos c = mc.player.getBlockPos();
        for (BlockPos pos : BlockPos.iterate(c.add(-10, -2, -10), c.add(10, 3, 10)))
            if (isBox(mc, pos) && !seen.containsKey(pos)) return true;
        return false;
    }

    private List<ItemStack> everything(MinecraftClient mc) {
        List<ItemStack> all = new ArrayList<>(mc.player.getInventory().main);
        seen.values().forEach(all::addAll);
        return all;
    }

    // Đã xem hết: cất đồ xong, hoặc quay lại rương có món cần lấy
    private void planNext(MinecraftClient mc) {
        List<ItemStack> all = everything(mc);
        if (!output.equals("keep") && !hasUnseen(mc)) {
            for (ItemStack g : mc.player.getInventory().main) {
                if (isMade(g) && !findPair(withBooks(g, all))) {
                    storing = true;
                    done = g.copy();
                    return;
                }
            }
        }
        if (seen.isEmpty()) { stop(mc, "Không thấy shulker/rương trong 10 block"); return; }
        if (!findPair(all)) { stop(mc, "Xong, không còn cặp đồ + sách nào ép được"); return; }
        ItemStack need = mc.player.getInventory().main.stream().anyMatch(x -> x == gear) ? book : gear;
        for (var entry : seen.entrySet()) {
            if (entry.getValue().stream().anyMatch(x -> ItemStack.areItemsAndComponentsEqual(x, need))) {
                BlockPos holder = entry.getKey();
                openBlock(mc, pos -> pos.equals(holder), "shulker/rương");
                return;
            }
        }
    }

    // Cùng loại đồ + cùng enchant (server có thể tự sửa lore, giá ép...)
    private static boolean sameGear(ItemStack a, ItemStack b) {
        return a.isOf(b.getItem()) && java.util.Objects.equals(a.get(DataComponentTypes.ENCHANTMENTS),
                b.get(DataComponentTypes.ENCHANTMENTS));
    }

    // Sách dùng được cho loại giáp đang cần ép
    private boolean bookCandidate(ItemStack b) {
        if (!b.isOf(Items.ENCHANTED_BOOK)) return false;
        Item[] samples = {Items.DIAMOND_HELMET, Items.DIAMOND_CHESTPLATE, Items.DIAMOND_LEGGINGS, Items.DIAMOND_BOOTS};
        for (Item item : samples) {
            ItemStack g = new ItemStack(item);
            EquipmentSlot slot = ((ArmorItem) item).getSlotType();
            boolean wanted = rules.isEmpty() ? slot == EquipmentSlot.LEGS || slot == EquipmentSlot.FEET
                    : rules.containsKey(slot);
            if (wanted && useful(g, b)) return true;
        }
        return false;
    }

    // ===== Sửa đồ bằng Mending =====
    private boolean needsRepair(ItemStack g) {
        if (!(g.getItem() instanceof ArmorItem) || !g.isDamaged() || !(candidate(g) || isMade(g))) return false;
        return g.getOrDefault(DataComponentTypes.ENCHANTMENTS, ItemEnchantmentsComponent.DEFAULT)
                .getEnchantmentEntries().stream()
                .anyMatch(e -> e.getKey().getKey().map(k -> k.getValue().getPath().equals("mending")).orElse(false));
    }

    // Đổi ô túi đồ với tay trái (40)
    private void swapOffhand(MinecraftClient mc, int i) {
        mc.interactionManager.clickSlot(mc.player.playerScreenHandler.syncId,
                i < 9 ? 36 + i : i, 40, SlotActionType.SWAP, mc.player);
    }

    private boolean startRepair(MinecraftClient mc) {
        var main = mc.player.getInventory().main;
        for (int i = 0; i < main.size(); i++) {
            if (!needsRepair(main.get(i))) continue;
            swapOffhand(mc, i);
            repairSlot = i;
            repairing = true;
            repairTicks = 0;
            returnOffhand = false;
            enchanting = false;
            storing = false;
            fetching = false;
            returning = home != null;
            release(mc);
            msg(mc, "Đồ bị hỏng, cầm tay trái farm cho Mending sửa rồi ép tiếp");
            wait = delay;
            return true;
        }
        return false;
    }

    private void repairTick(MinecraftClient mc) {
        if (mc.currentScreen != null || returning) return;
        ItemStack off = mc.player.getOffHandStack();
        // rút về ngay sau khi đưa qua thì server hay bỏ qua click
        if (++repairTicks < 30) return;
        if (off.getItem() instanceof ArmorItem && off.isDamaged()) return;
        boolean fixed = off.getItem() instanceof ArmorItem;
        endRepair(mc);
        if (!fixed) return;
        msg(mc, "Sửa xong, ép tiếp");
        home = mc.player.getPos();
        timeout = 0;
        walkTicks = 0;
        seen.clear();
        enchanting = true;
        wait = delay;
    }

    // Trả đồ về túi, totem (nếu có) về lại tay trái
    private void endRepair(MinecraftClient mc) {
        if (!repairing) return;
        repairing = false;
        returnOffhand = true;
    }

    // Trả cho tới khi tay trái thật sự hết giáp
    private void returnOffhandTick(MinecraftClient mc) {
        if (!returnOffhand || mc.currentScreen != null || ahStep != 0) return;
        if (!(mc.player.getOffHandStack().getItem() instanceof ArmorItem)) {
            returnOffhand = false;
            return;
        }
        swapOffhand(mc, repairSlot);
        wait = 10;
    }

    // Món giáp đúng loại cần ép và chưa đủ enchant
    private boolean candidate(ItemStack g) {
        if (!(g.getItem() instanceof ArmorItem armor)) return false;
        EquipmentSlot slot = armor.getSlotType();
        boolean wanted = rules.isEmpty() ? slot == EquipmentSlot.LEGS || slot == EquipmentSlot.FEET
                : rules.containsKey(slot);
        return wanted && !complete(g);
    }

    private boolean complete(ItemStack g) {
        if (!(g.getItem() instanceof ArmorItem armor)) return false;
        Set<String> want = rules.get(armor.getSlotType());
        if (want == null || want.isEmpty()) return false;
        Set<String> have = new HashSet<>();
        for (var entry : g.getOrDefault(DataComponentTypes.ENCHANTMENTS, ItemEnchantmentsComponent.DEFAULT)
                .getEnchantmentEntries())
            entry.getKey().getKey().ifPresent(k -> have.add(k.getValue().getPath()));
        return have.containsAll(want);
    }

    private void openBlock(MinecraftClient mc, Predicate<BlockPos> match, String name) {
        var p = mc.player;
        Vec3d eye = p.getEyePos();
        BlockPos c = p.getBlockPos(), target = null;
        double best = Double.MAX_VALUE;
        for (BlockPos pos : BlockPos.iterate(c.add(-10, -2, -10), c.add(10, 3, 10))) {
            if (!match.test(pos)) continue;
            double d = eye.squaredDistanceTo(Vec3d.ofCenter(pos));
            if (d < best) { best = d; target = pos.toImmutable(); }
        }
        if (target == null) { stop(mc, "Không thấy " + name + " trong 10 block"); return; }

        Vec3d center = Vec3d.ofCenter(target);
        // Nhìn thấy một điểm nào đó của block trong tầm tay thì mở luôn
        boolean reachable = false;
        double[][] offsets = {{0, 0, 0}, {0, 0.45, 0}, {0.3, 0.3, 0}, {-0.3, 0.3, 0}, {0, 0.3, 0.3}, {0, 0.3, -0.3}};
        for (double[] o : offsets) {
            Vec3d point = Vec3d.ofCenter(target).add(o[0], o[1], o[2]);
            BlockHitResult sight = mc.world.raycast(new RaycastContext(eye, point,
                    RaycastContext.ShapeType.OUTLINE, RaycastContext.FluidHandling.NONE, p));
            if (sight.getType() == HitResult.Type.BLOCK && sight.getBlockPos().equals(target)
                    && eye.distanceTo(sight.getPos()) <= 4.4) {
                center = sight.getPos();
                reachable = true;
                break;
            }
        }
        if (!reachable) {
            if (!autoWalk) {
                // không đi: rương xa thì bỏ qua, đe/barrel xa thì báo
                if (isBox(mc, target)) seen.put(target, new ArrayList<>());
                else stop(mc, name + " ngoài tầm với (đang tắt tự đi)");
                return;
            }
            // đụng vật cản quá lâu thì bỏ rương đó, sang cái khác
            if (walkTicks > 30 && p.horizontalCollision && isBox(mc, target)) {
                release(mc);
                walkTicks = 0;
                msg(mc, "Không tới được 1 " + name + ", bỏ qua");
                seen.put(target, new ArrayList<>());
                return;
            }
            if (++walkTicks > 100) {
                release(mc);
                msg(mc, "Bị kẹt khi đi tới " + name + ", thử lại");
                wait = 20;
                return;
            }
            boolean stuck = walkTicks > 15 && p.horizontalCollision;
            mc.options.leftKey.setPressed(stuck && (walkTicks / 20) % 2 == 0);
            mc.options.rightKey.setPressed(stuck && (walkTicks / 20) % 2 == 1);
            p.setYaw((float) Math.toDegrees(Math.atan2(center.z - eye.z, center.x - eye.x)) - 90f);
            mc.options.forwardKey.setPressed(true);
            mc.options.jumpKey.setPressed(p.horizontalCollision && p.isOnGround());
            return;
        }
        release(mc);
        double dx = center.x - eye.x, dy = center.y - eye.y, dz = center.z - eye.z;
        float yaw = (float) Math.toDegrees(Math.atan2(dz, dx)) - 90f;
        float pitch = (float) -Math.toDegrees(Math.atan2(dy, Math.hypot(dx, dz)));
        if (Math.abs(MathHelper.wrapDegrees(yaw - p.getYaw())) > 2 || Math.abs(pitch - p.getPitch()) > 2) {
            p.setYaw(yaw);
            p.setPitch(pitch);
            wait = 4; // chờ server nhận góc nhìn
            return;
        }
        if (++timeout > 5) { stop(mc, "Không mở được " + name); return; }
        if (!(p.raycast(4.5, 0f, false) instanceof BlockHitResult hit) || !hit.getBlockPos().equals(target)) {
            if (isBox(mc, target)) {
                msg(mc, "Bỏ qua 1 " + name + " bị che");
                seen.put(target, new ArrayList<>());
                timeout = 0;
            } else stop(mc, name + " bị block khác che");
            return;
        }
        current = target;
        mc.interactionManager.interactBlock(p, Hand.MAIN_HAND, hit);
        wait = delay * 3;
    }

    private void returnHome(MinecraftClient mc) {
        if (mc.currentScreen != null) return;
        var p = mc.player;
        double dx = home.x - p.getX(), dz = home.z - p.getZ();
        if (Math.hypot(dx, dz) <= 0.4) { returning = false; release(mc); return; }
        if (++walkTicks > 200) {
            returning = farming = false;
            release(mc);
            msg(mc, "Bị kẹt, không về được chỗ farm, đã tắt farm");
            return;
        }
        p.setYaw((float) Math.toDegrees(Math.atan2(dz, dx)) - 90f);
        p.setPitch(20f);
        mc.options.forwardKey.setPressed(true);
        mc.options.jumpKey.setPressed(p.horizontalCollision && p.isOnGround());
    }

    private void release(MinecraftClient mc) {
        if (walkTicks == 0) return;
        walkTicks = 0;
        mc.options.forwardKey.setPressed(false);
        mc.options.jumpKey.setPressed(false);
        mc.options.leftKey.setPressed(false);
        mc.options.rightKey.setPressed(false);
    }

    private void pickFromShulker(MinecraftClient mc, ScreenHandler h) {
        timeout = 0;
        var inv = mc.player.getInventory();
        List<ItemStack> here = new ArrayList<>();
        for (Slot s : h.slots)
            if (s.inventory != inv && s.hasStack()) here.add(s.getStack().copy());
        if (current != null) {
            seen.put(current, here);
            // rương đôi: đánh dấu luôn nửa còn lại là đã xem
            var state = mc.world.getBlockState(current);
            if (state.getBlock() instanceof ChestBlock && state.get(ChestBlock.CHEST_TYPE) != ChestType.SINGLE)
                seen.put(current.offset(ChestBlock.getFacing(state)), new ArrayList<>());
        }

        // Đủ cặp ở rương này + túi thì lấy luôn, không thì mới tính rương khác
        List<ItemStack> local = new ArrayList<>(inv.main);
        for (Slot s : h.slots)
            if (s.inventory != inv) local.add(s.getStack());
        if (!findPair(inv.main) && (findPair(local) || findPair(everything(mc)))) {
            for (ItemStack need : new ItemStack[]{gear, book}) {
                if (inv.main.stream().anyMatch(x -> ItemStack.areItemsAndComponentsEqual(x, need))) continue;
                for (Slot s : h.slots) {
                    if (s.inventory != inv && ItemStack.areItemsAndComponentsEqual(s.getStack(), need)) {
                        if (inv.getEmptySlot() < 0) { stop(mc, "Túi đầy"); return; }
                        click(mc, s.id);
                        wait = 2;
                        return; // tick sau cập nhật lại
                    }
                }
            }
        }
        // Chưa có sách chờ ép thì lấy sẵn một cuốn
        if (inv.main.stream().noneMatch(this::bookCandidate) && inv.getEmptySlot() >= 0) {
            for (Slot s : h.slots) {
                if (s.inventory != inv && bookCandidate(s.getStack())) {
                    click(mc, s.id);
                    wait = 2;
                    return;
                }
            }
        }
        // Chưa có món nào chờ ép thì lấy luôn, khỏi phải quay lại
        if (inv.main.stream().noneMatch(this::candidate) && inv.getEmptySlot() >= 0) {
            for (Slot s : h.slots) {
                if (s.inventory != inv && candidate(s.getStack())) {
                    click(mc, s.id);
                    wait = 2;
                    return;
                }
            }
        }
        mc.player.closeHandledScreen();
        current = null;
        wait = 2;
    }

    private int anvilTries, noOutput;

    // Mỗi bước chỉ click một lần rồi chờ server, dựa vào đúng những gì đang nằm trên đe
    private void useAnvil(MinecraftClient mc, AnvilScreenHandler h) {
        timeout = 0;
        var inv = mc.player.getInventory();
        ItemStack a = h.getSlot(0).getStack(), b = h.getSlot(1).getStack();
        ItemStack cursor = h.getCursorStack();
        wait = 2;

        // quá lâu không xong: đóng đe mở lại
        if (++anvilTries > 30) { closeAnvil(mc); return; }

        // đang cầm đồ trên chuột thì đặt xuống đúng chỗ
        if (!cursor.isEmpty()) {
            int to = -1;
            if (cursor.isOf(Items.ENCHANTED_BOOK) && !a.isEmpty() && b.isEmpty()) to = 1;
            else if (a.isEmpty() && cursor.getItem() instanceof ArmorItem) to = 0;
            else for (Slot s : h.slots)
                if (s.inventory == inv && !s.hasStack()) { to = s.id; break; }
            if (to < 0) closeAnvil(mc);
            else pickup(mc, to);
            return;
        }

        if (a.isEmpty()) {
            if (!findPair(inv.main)) { closeAnvil(mc); return; }
            for (Slot s : h.slots)
                if (s.inventory == inv && ItemStack.areItemsAndComponentsEqual(s.getStack(), gear)) {
                    toAnvil(mc, s.id);
                    return;
                }
            closeAnvil(mc);
            return;
        }

        if (b.isEmpty()) {
            for (Slot s : h.slots) {
                ItemStack x = s.getStack();
                if (s.inventory == inv && x.isOf(Items.ENCHANTED_BOOK)
                        && useful(a, x) && !hasFailed(a, x)) {
                    noOutput = 0;
                    toAnvil(mc, s.id);
                    return;
                }
            }
            closeAnvil(mc); // không có sách hợp với món đang trên đe
            return;
        }

        if (h.getSlot(2).getStack().isEmpty()) {
            if (++noOutput < 6) return; // chờ server tính kết quả
            failed.add(new ItemStack[]{a.copy(), b.copy()});
            closeAnvil(mc);
        } else if (!mc.player.isCreative() && mc.player.experienceLevel < h.getLevelCost()) {
            int cost = h.getLevelCost();
            anvilTries = 0;
            stop(mc, "Thiếu XP, cần " + cost + " level, đủ sẽ tự ép tiếp");
            resumeLevel = cost;
        } else {
            ItemStack in = a.copy();
            if (!in.isOf(Items.ENCHANTED_BOOK)) {
                made.removeIf(m -> sameGear(m, in));
                made.add(h.getSlot(2).getStack().copy());
            }
            click(mc, 2);
            anvilTries = 0;
            noOutput = 0;
            wait = delay * 2;
        }
    }

    // Shift-click lên đe; thử mấy lần không được thì nhấc đồ, tick sau đặt xuống
    private void toAnvil(MinecraftClient mc, int slot) {
        if (anvilTries < 8) click(mc, slot);
        else pickup(mc, slot);
    }

    private void closeAnvil(MinecraftClient mc) {
        anvilTries = 0;
        noOutput = 0;
        mc.player.closeHandledScreen();
    }

    private boolean isMade(ItemStack s) {
        if (made.stream().anyMatch(m -> sameGear(m, s))) return true;
        // Cất barrel: quần/giày đã có enchant trong túi cũng tính, khỏi bị sót
        // (bán AH thì chỉ bán đồ mod nhớ chắc là nó ép)
        if (!output.equals("barrel") || !(s.getItem() instanceof ArmorItem armor)) return false;
        EquipmentSlot slot = armor.getSlotType();
        return (slot == EquipmentSlot.LEGS || slot == EquipmentSlot.FEET) && s.hasEnchantments();
    }

    private List<ItemStack> withBooks(ItemStack g, List<ItemStack> all) {
        List<ItemStack> list = new ArrayList<>();
        list.add(g);
        for (ItemStack s : all)
            if (s.isOf(Items.ENCHANTED_BOOK)) list.add(s);
        return list;
    }

    private void fetch(MinecraftClient mc, GenericContainerScreenHandler h) {
        timeout = 0;
        fetching = false;
        if (mc.player.getInventory().getEmptySlot() < 0) { stop(mc, "Túi đầy"); return; }
        ItemStack want = parked.remove(0);
        for (Slot s : h.slots) {
            if (s.inventory != mc.player.getInventory() && sameGear(s.getStack(), want)) {
                done = s.getStack().copy();
                storing = true;
                click(mc, s.id);
                break;
            }
        }
        mc.player.closeHandledScreen();
        wait = delay;
    }

    private void store(MinecraftClient mc, GenericContainerScreenHandler h) {
        timeout = 0;
        for (Slot s : h.slots) {
            if (s.inventory == mc.player.getInventory()
                    && (output.equals("ah") ? isDone(s.getStack()) : isMade(s.getStack()))) {
                if (h.getInventory().containsAny(ItemStack::isEmpty)) {
                    if (output.equals("ah")) parked.add(s.getStack().copy());
                    click(mc, s.id);
                    wait = delay;
                } else {
                    stop(mc, "Barrel đầy");
                }
                return;
            }
        }
        storing = false;
        mc.player.closeHandledScreen();
        wait = delay;
    }

    // Tìm quần/giày + sách giúp tăng enchant, lưu vào gear/book
    private boolean findPair(List<ItemStack> items) {
        for (ItemStack g : items) {
            if (!(g.getItem() instanceof ArmorItem armor)) continue;
            EquipmentSlot slot = armor.getSlotType();
            if (rules.isEmpty() ? slot != EquipmentSlot.LEGS && slot != EquipmentSlot.FEET
                    : !rules.containsKey(slot)) continue;
            for (ItemStack b : items) {
                if (b.isOf(Items.ENCHANTED_BOOK) && useful(g, b) && !hasFailed(g, b)) {
                    gear = g;
                    book = b;
                    return true;
                }
            }
        }
        return false;
    }

    private boolean useful(ItemStack g, ItemStack b) {
        ItemEnchantmentsComponent have = g.getOrDefault(DataComponentTypes.ENCHANTMENTS, ItemEnchantmentsComponent.DEFAULT);
        ItemEnchantmentsComponent add = b.getOrDefault(DataComponentTypes.STORED_ENCHANTMENTS, ItemEnchantmentsComponent.DEFAULT);
        boolean better = false;
        for (var entry : add.getEnchantmentEntries()) {
            RegistryEntry<Enchantment> e = entry.getKey();
            if (e.isIn(EnchantmentTags.CURSE)) return false;
            if (!e.value().isAcceptableItem(g)) continue;
            // có quy tắc thì sách không được chứa enchant ngoài danh sách
            if (!rules.isEmpty() && g.getItem() instanceof ArmorItem armor
                    && !rules.getOrDefault(armor.getSlotType(), Set.of())
                    .contains(e.getKey().map(k -> k.getValue().getPath()).orElse(""))) return false;
            boolean conflict = have.getEnchantmentEntries().stream()
                    .anyMatch(o -> !o.getKey().equals(e) && !Enchantment.canBeCombined(e, o.getKey()));
            if (conflict) continue;
            int old = have.getLevel(e), lvl = entry.getIntValue();
            if (lvl > old || (lvl == old && old < e.value().getMaxLevel())) better = true;
        }
        return better;
    }

    private boolean hasFailed(ItemStack g, ItemStack b) {
        return failed.stream().anyMatch(f -> ItemStack.areItemsAndComponentsEqual(f[0], g)
                && ItemStack.areItemsAndComponentsEqual(f[1], b));
    }

    // Đổi chỗ ô túi đồ với ô hotbar đang cầm
    private void swap(MinecraftClient mc, int from, int held) {
        if (from == held) return;
        mc.interactionManager.clickSlot(mc.player.playerScreenHandler.syncId,
                from < 9 ? 36 + from : from, held, SlotActionType.SWAP, mc.player);
    }

    // Trả kiếm về tay
    private void restore(MinecraftClient mc) {
        if (ahStep > 0) {
            if (mc.currentScreen != null) mc.player.closeHandledScreen();
            mc.player.getInventory().selectedSlot = ahHeld;
        }
        ahStep = 0;
    }

    // So loại đồ + enchant, bỏ qua lore server tự thêm
    private boolean isDone(ItemStack s) {
        return s.isOf(done.getItem()) && Objects.equals(s.get(DataComponentTypes.ENCHANTMENTS),
                done.get(DataComponentTypes.ENCHANTMENTS));
    }

    // ===== Dò giá AH (tối đa 2 phút một lần) =====
    private static long parsePrice(String text) {
        var m = java.util.regex.Pattern.compile("([0-9][0-9.,]*)\\s*([kmb]?)").matcher(text.toLowerCase());
        if (!m.find()) return 0;
        String unit = m.group(2), num = m.group(1);
        num = unit.isEmpty() ? num.replaceAll("[.,]", "") : num.replace(',', '.');
        double mult = unit.equals("k") ? 1e3 : unit.equals("m") ? 1e6 : unit.equals("b") ? 1e9 : 1;
        try {
            return Math.round(Double.parseDouble(num) * mult);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    // true = đang bận dò giá, chưa đăng bán
    private boolean checkingPrice(MinecraftClient mc, ScreenHandler h) {
        if (priceFloor <= 0 || priceQuery.isEmpty()) return false;
        if (priceStep == 0) {
            if (priceUses > 0 && isDone(priced) && System.currentTimeMillis() - priceTime < 600_000) return false;
            if (mc.currentScreen != null) { mc.player.closeHandledScreen(); wait = delay; return true; }
            mc.player.networkHandler.sendChatCommand("ah " + priceQuery);
            priceStep = 1;
            priceTries = 0;
            wait = delay * 6;
            return true;
        }
        if (!(h instanceof GenericContainerScreenHandler)) {
            if (++priceTries < 8) { wait = 10; return true; }
            msg(mc, "Không mở được AH để dò giá, dùng giá cũ");
        } else {
            readPrices(mc, h);
            mc.player.closeHandledScreen();
        }
        priceStep = 0;
        priceTime = System.currentTimeMillis();
        priceUses = 3;
        priced = done.copy();
        wait = delay * 2;
        return true;
    }

    private void readPrices(MinecraftClient mc, ScreenHandler h) {
        String me = mc.player.getName().getString().toLowerCase();
        long best = 0;
        List<Long> found = new ArrayList<>();
        String sample = null;
        for (Slot s : h.slots) {
            if (s.inventory == mc.player.getInventory() || !isDone(s.getStack())) continue; // đúng loại đồ + đúng bộ enchant
            var lore = s.getStack().get(DataComponentTypes.LORE);
            if (lore == null) continue;
            long price = 0;
            boolean mine = false;
            for (Text t : lore.lines()) {
                String line = t.getString().replaceAll("§.", "");
                if (sample == null && line.contains("$")) sample = line;
                if (line.toLowerCase().contains(me)) mine = true;
                String plain = plain(line);
                if (price == 0 && !plain.contains("thue") && (line.contains("$") || plain.startsWith("gia")
                        || line.matches("[^0-9A-Za-z]*[0-9][0-9.,]*\\s*[kKmMbB]\\s*")))
                    price = parsePrice(line.substring(Math.max(0, line.indexOf('$') + 1)));
            }
            // server xếp giá thấp nhất lên đầu: gom 3 món đầu không phải của mình
            if (!mine && price > 0) found.add(price);
            if (found.size() == 3) break;
        }
        if (!found.isEmpty()) {
            Collections.sort(found);
            best = found.get(found.size() / 2); // giá ở giữa, bỏ qua đứa phá giá
        }
        if (best == 0) {
            autoPrice = 0;
            msg(mc, "Không đọc được giá trên AH, dùng giá " + ahPrice + (sample == null ? "" : " | lore: " + sample));
            return;
        }
        autoPrice = Math.max(priceFloor, best - 50_000);
        msg(mc, "Giá 3 món đầu " + found + ", đăng " + autoPrice);
    }

    private void sellAh(MinecraftClient mc, ScreenHandler h) {
        if (ahPrice.isEmpty()) { stop(mc, "Chưa đặt giá, gõ /ef ah <giá>"); return; }
        if (ahStep == 0 && checkingPrice(mc, h)) return;
        var inv = mc.player.getInventory();
        if (ahStep == 0) {
            if (mc.currentScreen != null) return;
            int from = -1;
            for (int i = 0; i < inv.main.size(); i++)
                if (isDone(inv.main.get(i))) { from = i; break; }
            if (from < 0) { storing = false; return; }
            ahHeld = inv.selectedSlot; // ô đang cầm kiếm
            ahFrom = from;
            if (from >= 9) {
                // đồ nằm trong túi: đưa xuống hotbar (ưu tiên ô trống)
                ahFrom = ahHeld == 8 ? 7 : 8;
                for (int i = 0; i < 9; i++)
                    if (i != ahHeld && inv.main.get(i).isEmpty()) { ahFrom = i; break; }
                swap(mc, from, ahFrom);
            }
            inv.selectedSlot = ahFrom;
            ahStep = 1;
            timeout = 0;
            wait = delay * 3;
        } else if (ahStep == 1) {
            inv.selectedSlot = ahFrom;
            if (!isDone(mc.player.getMainHandStack())) {
                if (++timeout > 5) {
                    stop(mc, "Không cầm được " + done.getName().getString() + ", đang cầm: "
                            + mc.player.getMainHandStack().getName().getString());
                } else {
                    ahStep = 0;
                    inv.selectedSlot = ahHeld;
                    wait = delay * 2;
                }
                return;
            }
            sawFull = false;
            ahWaits = 0;
            String price = priceFloor > 0 && autoPrice > 0 ? Long.toString(autoPrice) : ahPrice;
            mc.player.networkHandler.sendChatCommand("ah sell " + price);
            ahStep = 2;
            wait = delay * 8;
        } else if (ahStep == 2) {
            if (h instanceof GenericContainerScreenHandler) {
                if (ahConfirmSlot < 0 || ahConfirmSlot >= h.slots.size()) {
                    for (Slot s : h.slots)
                        if (s.inventory != inv && s.hasStack())
                            msg(mc, "ô " + s.id + ": " + s.getStack().getName().getString());
                    stop(mc, "Gõ /ef confirm <số ô nút xác nhận> rồi bấm K lại");
                    return;
                }
                pickup(mc, ahConfirmSlot);
            }
            ahStep = 3;
            wait = delay * 4;
        } else {
            if (mc.currentScreen != null) mc.player.closeHandledScreen();
            if (sawFull) {
                msg(mc, "AH hết slot, cất tạm vào barrel");
                ahFull = true;
                ahRetry = 0; // chờ có người mua
                ahFails = 0;
                inv.selectedSlot = ahHeld;
                ahStep = 0;
                wait = delay;
                return;
            }
            if (isDone(mc.player.getMainHandStack())) {
                if (++ahWaits < 10) { wait = 10; return; } // server lag, chờ thêm
                inv.selectedSlot = ahHeld;
                ahStep = 0;
                if (++ahFails < 3) { wait = 40; return; }  // đăng lại
                msg(mc, "Đăng AH lỗi 3 lần, cất barrel, 1 phút nữa thử lại");
                ahFails = 0;
                ahFull = true;
                ahRetry = 1200;
                return;
            }
            ahFails = 0;
            if (relistAt == 0) startRelistTimer();
            priceUses--;
            for (int i = 0; i < made.size(); i++)
                if (sameGear(made.get(i), done)) { made.remove(i); break; }
            inv.selectedSlot = ahHeld;
            ahStep = 0;
            timeout = 0;
            storing = false;
            wait = delay;
        }
    }

    private void pickup(MinecraftClient mc, int slot) {
        mc.interactionManager.clickSlot(mc.player.currentScreenHandler.syncId, slot, 0, SlotActionType.PICKUP, mc.player);
    }

    private void click(MinecraftClient mc, int slot) {
        mc.interactionManager.clickSlot(mc.player.currentScreenHandler.syncId, slot, 0, SlotActionType.QUICK_MOVE, mc.player);
    }

    private void stop(MinecraftClient mc, String why) {
        enchanting = false;
        returning = home != null;
        timeout = 0;
        release(mc);
        if (mc.currentScreen != null) mc.player.closeHandledScreen();
        restore(mc);
        msg(mc, why);
    }
}
