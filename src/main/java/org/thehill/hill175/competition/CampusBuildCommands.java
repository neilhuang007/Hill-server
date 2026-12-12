package org.thehill.hill175.competition;

import com.destroystokyo.paper.event.brigadier.AsyncPlayerSendCommandsEvent;
import com.mojang.brigadier.arguments.StringArgumentType;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.TileState;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.ItemType;
import org.thehill.hill175.blueprint.BlueprintService;
import org.thehill.hill175.listener.CampusSafetyListener;
import org.thehill.hill175.model.Entry;
import org.thehill.hill175.replay.BuildRecorder;
import org.thehill.hill175.replay.IncidentReplayService;
import org.thehill.hill175.ui.InstructionText;
import org.thehill.hill175.undo.CampusUndoService;

import java.util.Set;

/** Student commands are handled locally. The vanilla commands and their permissions stay untouched. */
public final class CampusBuildCommands implements Listener {
    private static final String GIVE_USAGE = "Use /give @s <item> [count]. Try /give @s bricks 16.";
    private static final String SET_USAGE = "Use /setblock <x> <y> <z> <block> [keep|replace]. Try /setblock ~ ~2 ~ glass.";
    private static final Set<String> BLOCKED_ITEMS = Set.of("air", "command_block_minecart", "debug_stick", "knowledge_book",
            "end_crystal", "tnt_minecart");
    private final CompetitionModule competition;
    private final BlueprintService blueprint;
    private final CampusUndoService undo;
    private final BuildRecorder recorder;
    private final IncidentReplayService incidents;

    public CampusBuildCommands(CompetitionModule competition, BlueprintService blueprint, CampusUndoService undo,
                               BuildRecorder recorder, IncidentReplayService incidents) {
        this.competition = competition;
        this.blueprint = blueprint;
        this.undo = undo;
        this.recorder = recorder;
        this.incidents = incidents;
    }

    private Entry campus(Player player) {
        if (!player.isOnline() || player.getGameMode() != GameMode.CREATIVE) return null;
        return competition.editableOwnedCampus(player).filter(entry -> entry.containsEditable(player.getLocation())).orElse(null);
    }

    /** Advertise syntax only in the owner's client command tree. Permission is checked afresh on every use. */
    @EventHandler
    public void onCommands(AsyncPlayerSendCommandsEvent<CommandSourceStack> event) {
        if (event.isAsynchronous() || campus(event.getPlayer()) == null) return;
        var root = event.getCommandNode();
        // This is the outgoing tree. Use Brigadier's wire types here, since Paper's server wrappers cannot be sent.
        var item = Commands.argument("item [count]", StringArgumentType.greedyString()).executes(context -> 1);
        root.addChild(Commands.literal("give").then(Commands.literal("@s").then(item))
                .then(Commands.literal(event.getPlayer().getName()).then(item)).build());
        root.addChild(Commands.literal("setblock").then(Commands.argument("x y z block [keep|replace]",
                StringArgumentType.greedyString()).executes(context -> 1)).build());
    }

    /** Run after access, minigame and preview checks and before the general Hill command allowlist. */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onCommand(PlayerCommandPreprocessEvent event) {
        String raw = event.getMessage();
        int space = raw.indexOf(' ');
        String command = space < 0 ? raw : raw.substring(0, space);
        boolean give = command.equalsIgnoreCase("/give");
        if (!give && !command.equalsIgnoreCase("/setblock")) return;
        event.setCancelled(true);
        Player player = event.getPlayer();
        Entry entry = campus(player);
        if (entry == null) {
            InstructionText.send(player, "Use this command while building in your own campus. Use /campus home to return.");
            return;
        }
        if (raw.length() > 256) {
            InstructionText.send(player, give ? GIVE_USAGE : SET_USAGE);
            return;
        }
        String[] words = raw.stripTrailing().split(" +");
        if (give) give(player, words);
        else setBlock(player, entry, words);
    }

    private void give(Player player, String[] words) {
        if ((words.length != 3 && words.length != 4) || !CampusBuildMaterials.ITEM.matcher(words[2]).matches()
                || words.length == 4 && !words[3].matches("[1-9][0-9]?")) {
            InstructionText.send(player, GIVE_USAGE);
            return;
        }
        if (!words[1].equals("@s") && !words[1].equalsIgnoreCase(player.getName())) {
            InstructionText.send(player, "You can give items only to yourself. Use /give @s <item> [count].");
            return;
        }
        NamespacedKey key = NamespacedKey.minecraft(words[2].replaceFirst("^minecraft:", ""));
        ItemType item = Registry.ITEM.get(key);
        Material material = item == null ? null : item.asMaterial();
        if (material == null || BLOCKED_ITEMS.contains(key.getKey()) || CampusBuildMaterials.BLOCKED_BLOCKS.contains(key.toString())
                || CampusSafetyListener.isMobItem(material)
                || !player.getWorld().isEnabled(item)) {
            player.sendMessage("That item is unavailable for campus building.");
            return;
        }
        int count = words.length == 4 ? Integer.parseInt(words[3]) : 1;
        if (count > item.getMaxStackSize()) {
            player.sendMessage(item.getMaxStackSize() == 1 ? "You can request only one of this item at a time."
                    : "Choose between 1 and " + item.getMaxStackSize() + " of this item.");
            return;
        }
        var remaining = player.getInventory().addItem(item.createItemStack(count));
        int added = count - remaining.values().stream().mapToInt(ItemStack::getAmount).sum();
        player.sendMessage("Added " + added + " " + key.getKey() + "." + (added < count ? " Your inventory is full." : ""));
    }

    private void setBlock(Player player, Entry entry, String[] words) {
        if ((words.length != 5 && words.length != 6) || !CampusBuildMaterials.BLOCK_STATE.matcher(words[4]).matches()
                || words.length == 6 && !words[5].equals("keep") && !words[5].equals("replace")) {
            InstructionText.send(player, SET_USAGE);
            return;
        }
        World world = player.getWorld();
        Location origin = player.getLocation();
        Location target;
        BlockData data;
        try {
            target = new Location(world, coordinate(words[1], origin.getBlockX()), coordinate(words[2], origin.getBlockY()),
                    coordinate(words[3], origin.getBlockZ()));
            data = Bukkit.createBlockData(words[4]);
        } catch (IllegalArgumentException | ArithmeticException invalid) {
            InstructionText.send(player, SET_USAGE);
            return;
        }
        int x = target.getBlockX(), y = target.getBlockY(), z = target.getBlockZ();
        if (y < world.getMinHeight() || y >= world.getMaxHeight() || !entry.containsEditable(target)
                || !competition.mayBuild(player, target)) {
            player.sendMessage("Choose a block inside your editable campus area.");
            return;
        }
        if (!world.isChunkLoaded(x >> 4, z >> 4)) {
            player.sendMessage("Move closer to that block and try again.");
            return;
        }
        Block block = target.getBlock();
        if (words.length == 6 && words[5].equals("keep") && !block.isEmpty()) {
            player.sendMessage("That space is already occupied.");
            return;
        }
        BlockState before = block.getState();
        if (protectedBlock(before.getType()) || before instanceof TileState || protectedBlock(data.getMaterial())
                || !world.isEnabled(data.getMaterial().asBlockType())
                || data.createBlockState() instanceof TileState) {
            player.sendMessage("Choose ordinary blocks without stored data, such as bricks or glass.");
            return;
        }
        if (before.getBlockData().equals(data)) {
            player.sendMessage("That block is already in place.");
            return;
        }
        if (!blueprint.changed(world, x, z)) {
            player.sendMessage("Your campus is temporarily locked. Please try again later.");
            return;
        }
        // Direct block writes do not fire a placement event. Capture the original terrain before the write.
        var replay = recorder == null ? null : recorder.prepareWorldEdit(player, world);
        if (replay != null) replay.beforeWrite(x, z);
        block.setBlockData(data, false);
        undo.recordReplacement(player, before);
        if (replay != null) replay.successful(x, y, z, before.getBlockData().getAsString(), block.getBlockData().getAsString());
        if (incidents != null) incidents.recordReplacement(player, before, block.getType());
        player.sendMessage("Set block at " + x + ", " + y + ", " + z + ".");
    }

    private static boolean protectedBlock(Material material) {
        return CampusBuildMaterials.BLOCKED_BLOCKS.contains(material.getKey().toString())
                || material == Material.FIRE || material == Material.SOUL_FIRE || material == Material.CAVE_AIR
                || material == Material.VOID_AIR || material == Material.BUBBLE_COLUMN;
    }

    private static int coordinate(String text, int origin) {
        if (text.equals("~")) return origin;
        if (text.startsWith("~")) return Math.addExact(origin, Integer.parseInt(text.substring(1)));
        return Integer.parseInt(text);
    }
}
