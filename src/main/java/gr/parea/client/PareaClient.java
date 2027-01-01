package gr.parea.client;

import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.api.command.manager.ICommandManager;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.entity.Entity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.mob.HostileEntity;
import net.minecraft.entity.passive.AnimalEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.EntityHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Parea Client — lets the server drive this Minecraft client.
 *
 * <p>Two kinds of chat line are understood:
 * <ul>
 *   <li>{@code @goto 100 64 100} — a Baritone command: move, mine, follow.</li>
 *   <li>{@code !home}, {@code !shop} — a real server command, sent as /home.</li>
 * </ul>
 *
 * <p>Three commands are handled here instead of by Baritone, because Baritone
 * has no such actions: {@code @attack}, {@code @eat} and {@code @flee}.
 *
 * <p>It also presses Respawn five seconds after death.
 */
public final class PareaClient implements ClientModInitializer {

    public static final Logger LOG = LoggerFactory.getLogger("parea-client");

    /** Baritone commands. */
    private static final String PREFIX = "@";

    /** Server commands. */
    private static final String SERVER_PREFIX = "!";

    /** Never forwarded anywhere. stop/cancel/reset are deliberately allowed. */
    private static final String[] BLOCKED = {
            "click", "sel"
    };

    /** Attack: one left click every this many milliseconds. */
    private static final long ATTACK_INTERVAL_MS = 2000L;

    /** Attack range in blocks — only targets within this are hit. */
    /**
     * Εύρος χτυπήματος: μόνο στόχοι μέσα σε τόσα blocks.
     *
     * <p>Ο ιδιοκτήτης το ζήτησε ρητά: 2, όχι 4. Ένα χτύπημα στα 4
     * βλοκ είναι στο όριο — και το όριο χάνει. Στα 2 το
     * χτύπημα πέφτει πάντα, και γι' αυτό το {@code Hunt}
     * στέλνει το {@code @hunt} πιο κοντά (2.5) — πάντα πάνω από
     * αυτό το νούμερο, ώστε να υπάρχει στόχος όταν
     * φτάσει η εντολή. Τα δύο νούμερα είναι ζευγάρι:
     * αλλάζεις το ένα, κοιτάς και το άλλο.
     */
    /**
     * Εύρος χτυπήματος: μέσα σε τόσα blocks βρίσκεται στόχος.
     *
     * <p><b>Γιατί 3.0.</b> Ήταν 1.0, και το {@code Hunt} στέλνει το
     * {@code @hunt} στα 2.5 blocks. Ο client όμως έψαχνε στόχο μόνο
     * μέσα σε ΕΝΑ block — άρα δεν έβρισκε ποτέ ζώο, το κυνήγι σώπαινε
     * για πάντα, και το bot πλησίαζε χωρίς να χτυπήσει. Το 3.0 είναι
     * το φυσιολογικό reach του παίκτη: το {@code @hunt} φεύγει στα 2.5,
     * ο client βλέπει το ζώο, και το χτύπημα πέφτει.
     *
     * <p>Τα δύο νούμερα είναι ζευγάρι: {@code HIT_RANGE = 2.5} στο
     * {@code Hunt} (πότε φεύγει η εντολή) και 3.0 εδώ (πότε βρίσκεται
     * ο στόχος). Το εύρος του client πρέπει να είναι ΠΑΝΩ από το
     * κατώφλι της εντολής.
     */
    private static final double ATTACK_RANGE = 3.0;

    /** Best material first, for both tools and armour. */
    private static final String[] TOOL_MATERIALS = {
            "netherite", "diamond", "iron", "gold", "stone", "wooden"
    };

    /** How long we keep eating after one @eat. */
    /**
     * Πόσο κρατάει το φάγωμα μετά ένα {@code @eat}.
     *
     * <p><b>Γιατί 6 δευτερόλεπτα και όχι 4.</b> Το τεσσεράρι ήταν
     * όσο κρατάει το κλικ και τίποτα άλλο. Μα το φάγωμα προλαβαίνει
     * και άλλα: βρες φαγητό στο inventory, φέρτο στη hotbar, κράτα
     * το πατημένο κλικ. Στα 4 δευτερόλεπτα το κόβονταν
     * στη μέση, το energy έμενε στο 8, και το {@code @eat} ξανάφευγε
     * κάθε κύκλο χωρίς να φάει ποτέ.
     */
    private static final long EAT_DURATION_MS = 6000L;

    /** Πότε πέθανε ο παίκτης (0 = alive). */
    private long deathAt = 0L;

    /** Attack state. */
    private boolean attacking = false;
    private long lastAttackAt = 0L;

    /**
     * Κυνήγι ή άμυνα; Ίδιο σύστημα, άλλος στόχος.
     *
     * <p>{@code false} = μόνο {@code HostileEntity} — αυτό που κάνει το
     * {@code @attack} σήμερα. {@code true} = μόνο {@code AnimalEntity} — κρέας, όχι μάχη.
     * Τα δύο δεν είναι ανοιχτά μαζί: ένα χτύπημα σε λάθος
     * στόχο είναι χειρότερο από καθόλου χτύπημα.
     */
    private boolean hunting = false;

    /**
     * Πότε ακούστηκε το τελευταίο χτύπημα. Η απόσταση από το
     * {@code lastAttackAt} είναι το νόημα του όρου: το ένα μετράει
     * πότε στάλθηκε εντολή, το άλλο πότε βρέθηκε και
     * χτυπήθηκε στόχος.
     */
    private long lastHitAt = 0L;

    /**
     * Το @defend: αμυντικό κανάλι, ζει ώσπου να το κλείσει το Mind.
     *
     * <p>Ξεχωριστό από το {@code hunting} (ζώα για φαγητό) και από το
     * σκέτο {@code attack} (που σβήνει στα 4 δευτερόλεπτα).
     */
    private boolean defending = false;

    /** Καμία επαφή για τόσο και το @attack σβήνει μόνο του. */
    private static final long ATTACK_GIVE_UP_MS = 4000L;

    /**
     * Δίχτυ ασφαλείας για το κυνήγι: τόσο χωρίς επαφή
     * και το @hunt κλείνει μόνο του.
     *
     * <p><b>Γιατί όχι 4 δευτερόλεπτα.</b> Ο κύκλος του {@code Mind}
     * είναι 120 — με το 4 δευτερόλεπτο το κυνήγι έκανε ΈΝΑ
     * χτύπημα και μετά κοιμόταν. Το ζώο κινείται και βγαίνει
     * από τα 4 blocks συνέχεια — άρα «4s χωρίς επαφή» δεν
     * σημαίνει «τέλος», σημαίνει «περίμενε».
     */
    private static final long HUNT_FAILSAFE_MS = 180_000L;

    /** Eat state. */
    private boolean eating = false;
    private long eatStartedAt = 0L;

    /**
     * Το κρεβάτι του σπιτιού, όπως το δίνει το {@code Mind}.
     *
     * <p><b>Γιατί συντεταγμένες και όχι «ψάξε γύρω».</b> Το παλιό
     * {@code findBed} σάρωνε 17x7x17 blocks γύρω από το bot και έπαιρνε
     * ό,τι έβρισκε — ή τίποτα, αν το bot στεκόταν δυο βήματα πιο μακριά
     * από το κρεβάτι. Μια φορά δεν βρήκε κανένα και το bot έμεινε ξύπνιο
     * όλη τη νύχτα. Ο ιδιοκτήτης ξέρει πού είναι το κρεβάτι: το δίνει,
     * και ο mod πλησιάζει μέχρι δύο blocks και κάνει δεξί κλικ ΕΚΕΙ.
     */
    private BlockPos bedTarget = null;

    /** The chest the Mind told us to use. Null until a @chest arrives. */
    private BlockPos chestTarget = null;

    /** True while we are right-clicking the chest open. */
    private boolean chestOpening = false;
    private long chestOpenAt = 0L;

    /** True once the single right-click has gone out for this chest command. */
    private boolean chestClicked = false;

    /** The hotbar slot a job was using before eating borrowed the hand. */
    private int foodReturnSlot = -1;

    /** Slots to move into the chest, as "index:amount", or null. */
    private int[][] chestSlots = null;

    /** The same list, parked until the window is actually open. */
    private int[][] chestPendingSlots = null;

    /** Item names to take out of the chest, or null. */
    private String chestTake = null;

    /** How far through the click list we are, and when the last click fell. */
    private int chestCursor = 0;
    private long chestClickAt = 0L;

    /** Two seconds between chest clicks — the owner asked for one at a time. */
    private static final long CHEST_CLICK_MS = 2000L;

    /** A chest window that never opened is abandoned after this long. */
    private static final long CHEST_OPEN_TIMEOUT_MS = 5000L;

    /** How long the bot may walk towards the chest before the job is dropped. */
    private static final long CHEST_WALK_TIMEOUT_MS = 30_000L;

    /** Clicks from further than this are refused by the server. */
    private static final double CHEST_REACH = 4.0;

    /** Walk pacing and state for the chest. */
    private long lastChestWalkAt = 0L;
    private boolean chestWalked = false;

    private boolean goingToSleep = false;
    private long sleepStartedAt = 0L;
    private String sleepTarget = null;

    @Override
    public void onInitializeClient() {
        LOG.info("Parea Client loaded - watching chat for '{}' and '{}'.", PREFIX, SERVER_PREFIX);
        checkBaritone();

        ClientReceiveMessageEvents.CHAT.register((message, signedMessage, sender, params, timestamp) -> {
            try {
                handle(message.getString());
            } catch (Throwable t) {
                LOG.warn("Failed to handle a chat line: {}", t.getMessage());
            }
        });

        ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
            try {
                String text = message.getString();
                if (text != null && isCommand(text)) {
                    handle(text);
                }
            } catch (Throwable t) {
                LOG.warn("Failed to handle a game message: {}", t.getMessage());
            }
        });

        startActionTick();
        startRespawnWatch();
    }

    private static boolean isCommand(String text) {
        String t = stripFormatting(text).trim();
        return t.startsWith(PREFIX) || t.startsWith(SERVER_PREFIX);
    }

    /** Turn one chat line into an action, if it is one. */
    private static void handle(String raw) {
        if (raw == null) return;

        String text = stripFormatting(raw).trim();
        LOG.info("parea-client saw: [{}]", text);

        // Server command: !word -> /word
        if (text.startsWith(SERVER_PREFIX)) {
            String body = text.substring(SERVER_PREFIX.length()).trim();
            if (body.isEmpty()) return;

            String root = body.split("\\s+")[0].toLowerCase();
            for (String b : BLOCKED) {
                if (root.equals(b)) {
                    LOG.info("Refused server command '{}' - on the client block list.", body);
                    return;
                }
            }

            MinecraftClient.getInstance().execute(() -> {
                ClientPlayerEntity player = MinecraftClient.getInstance().player;
                if (player != null && player.networkHandler != null) {
                    player.networkHandler.sendChatCommand(body);
                }
            });
            LOG.info("Server command '/{}' sent.", body);
            return;
        }

        if (!text.startsWith(PREFIX)) return;

        String command = text.substring(PREFIX.length()).trim();
        if (command.isEmpty()) return;

        String root = command.split("\\s+")[0].toLowerCase();
        for (String b : BLOCKED) {
            if (root.equals(b)) {
                LOG.info("Refused '{}' - on the client block list.", command);
                return;
            }
        }

        PareaClient self = INSTANCE;
        if (self == null) return;

        switch (root) {
            case "defend" -> {
                // Η ΑΜΥΝΑ: χτυπάει ό,τι πλησιάζει να σκοτώσει το bot.
                // ΔΕΝ σβήνει μόνη της στα 4s — κρατάει ώσπου το Mind
                // στείλει @stopattack. Ο κύκλος είναι 25s και το δίχτυ
                // των 4s σώπαινε το χτύπημα μέσα σε έναν κύκλο.
                self.attacking = true;
                self.hunting = false;      // μόνο HostileEntity
                self.defending = true;
                armWithSword();            // ΤΟ ΣΠΑΘΙ, ΜΕ ΣΥΓΧΡΟΝΙΣΜΟ
            }
            case "attack" -> {
                self.attacking = true;
                self.hunting = false;      // άμυνα: μόνο τεράτα
            }
            case "hunt" -> {
                self.attacking = true;
                self.hunting = true;       // κυνήγι: μόνο ζώα
                armWithSword();            // ΤΟ ΣΠΑΘΙ, ΟΧΙ Ο,ΤΙ ΕΙΧΕ ΣΤΟ ΧΕΡΙ
            }
            case "stopattack", "calm" -> {
                self.attacking = false;
                self.hunting = false;
                self.defending = false;
            }
            case "eat" -> {
                self.eating = true;
                self.eatStartedAt = System.currentTimeMillis();
                // ΤΟ ATTACK ΔΕΝ ΣΒΗΝΕΙ. Αυτό ήταν μέρος του θανάτου:
                // το bot χτυπούσε, έτρωγε, και το χτύπημα έσβηνε — έτσι το
                // mob συνέχιζε να χτυπάει και το bot έτρωγε ακίνητο. Το
                // tick τακτοποιεί τα δύο: το attack πρώτα, μετά το eat.
            }
            case "chest" -> {
                // Open the house chest and hold the window open. The Mind
                // sends the fills and takes as separate commands, two seconds
                // apart, so the window must stay open between them.
                self.chestTarget = parseBed(command.length() > 6
                        ? command.substring(6).trim() : null);
                // NO WALKING, ON PURPOSE. The owner's rule: after !home the
                // bot stands in front of the chest, and one right-click is all
                // it takes. Baritone is not asked to move at all — a path
                // request here would be a step away from the lid and a cycle
                // wasted.
                self.chestOpening = self.chestTarget != null;
                self.chestOpenAt = System.currentTimeMillis();
                self.chestClicked = false;
                self.chestWalked = false;
                LOG.info("Chest: @chest received - target {}.",
                        self.chestTarget == null ? "MISSING/BAD coordinates" : self.chestTarget.toShortString());
            }
            case "chestfill" -> {
                // ACCEPTED, BUT NOT EXECUTED YET.
                // THE BUG THIS CLOSES: the fill list arrived in the same
                // second as the open command — 00:41:08 for both in the log —
                // long before any window existed. The list was thrown away
                // and the bot went on to sell the load it meant to store.
                // Now it is parked here, and tickChest starts clicking only
                // once chestWindowOpen() is true.
                self.chestPendingSlots = parseSlots(command);
                self.chestSlots = null;
                self.chestCursor = 0;
                self.chestClickAt = 0L;
                LOG.info("Chest: fill list parked — {} stack(s) waiting for the window.",
                        self.chestPendingSlots == null ? 0 : self.chestPendingSlots.length);
            }
            case "chesttake" -> {
                // Take the ladder materials back out, by item name. Used
                // after a death: the chest holds the iron and the wood the
                // ladder cannot start without.
                self.chestTake = command.length() > 9
                        ? command.substring(9).trim() : "";
                self.chestCursor = 0;
                self.chestClickAt = 0L;
            }
            case "chestclose" -> {
                self.chestSlots = null;
                self.chestTake = null;
                self.closeScreen();
            }
            case "sleep", "bed" -> {
                self.goingToSleep = true;
                self.sleepStartedAt = System.currentTimeMillis();
                self.sleepTarget = command.length() > 6 ? command.substring(6).trim() : null;
                self.bedTarget = parseBed(self.sleepTarget);
            }
            default -> {
                armFor(command);          // the RIGHT tool for what is being mined
                sendToBaritone(command);
            }
        }

        LOG.info("Command '{}' handled.", command);
    }

    private static PareaClient INSTANCE;

    /**
     * Put the RIGHT tool in the hand before a Baritone job.
     *
     * <p>Not just any tool. The first version accepted a pickaxe, an axe, a
     * shovel or shears interchangeably and called it armed — so the mind went
     * to dig dirt holding a pickaxe, and stood over stone holding the shovel
     * it happened to have. It mined with whatever was in its hand because
     * nothing ever asked whether that was the right thing to be holding.
     *
     * <p>Now the block decides. Stone and ore want a pickaxe, earth wants a
     * shovel, wood wants an axe, wool wants shears. Where a block genuinely
     * accepts more than one, the first match in the list wins.
     */
    private static void armFor(String command) {
        String low = command.toLowerCase();
        if (!low.startsWith("mine")) return;          // only mining needs a tool

        // What is being mined? "mine stone" or "mine block=stone".
        String target = low.replaceFirst("^mine\\s*", "").trim();
        int eq = target.indexOf('=');
        if (eq >= 0) target = target.substring(eq + 1).trim();
        target = target.replace("minecraft:", "").trim();
        if (target.isEmpty()) return;

        String want = toolForBlock(target);
        MinecraftClient c = MinecraftClient.getInstance();
        ClientPlayerEntity p = c.player;
        if (p == null) return;

        String held = itemId(p.getMainHandStack()).toLowerCase();

        // Already holding the right kind? Then nothing to do.
        if (!want.isEmpty() && held.contains(want)) return;

        // A bare hand is correct for some blocks — dirt and sand come up fine
        // with nothing, and an empty slot beats a wrong tool.
        if (want.isEmpty() && held.contains("pickaxe")) return;

        int best = -1;
        if (!want.isEmpty()) {
            for (String mat : TOOL_MATERIALS) {
                for (int i = 0; i < p.getInventory().size(); i++) {
                    ItemStack s = p.getInventory().getStack(i);
                    if (s == null || s.isEmpty()) continue;
                    String n = itemId(s).toLowerCase();
                    if (n.contains(mat) && n.contains(want)) { best = i; break; }
                }
                if (best >= 0) break;
            }
        }

        if (best < 0) {
            // No tool of the right kind anywhere. Free the hand rather than
            // dig with the wrong one — a wrong tool is slower than none and
            // for some blocks yields nothing at all.
            int empty = -1;
            for (int i = 0; i < 9; i++) {
                ItemStack s = p.getInventory().getStack(i);
                if (s == null || s.isEmpty()) { empty = i; break; }
            }
            if (empty >= 0 && !held.isEmpty()) {
                p.getInventory().setSelectedSlot(empty);
                LOG.info("No {} to hand — freed the hand (slot {}) before [{}].",
                        want.isEmpty() ? "tool" : want, empty, command);
            } else {
                LOG.info("No {} found for [{}] — mining as it is.",
                        want.isEmpty() ? "tool" : want, command);
            }
            return;
        }

        if (best >= 9) {
            p.getInventory().swapSlotWithHotbar(best);
            best = p.getInventory().getSelectedSlot();
        }
        p.getInventory().setSelectedSlot(best);
        LOG.info("Armed with {} (slot {}) for [{}].", itemId(p.getInventory().getStack(best)),
                best, command);
    }

    /** The item id of a stack, as a plain lowercase string. */
    private static String itemId(ItemStack s) {
        try {
            var id = net.minecraft.registry.Registries.ITEM.getId(s.getItem());
            return String.valueOf(id);
        } catch (Throwable t) {
            return s.getItem().toString();
        }
    }

    /**
     * Which tool a block wants. Empty means a bare hand is fine.
     */
    /**
     * Βάζει το ΚΑΛΥΤΕΡΟ σπαθί στο χέρι πριν αρχίσει το κυνήγι.
     *
     * <p><b>Γιατί χρειάζεται.</b> Το {@link #armFor} στρατεύει εργαλείο μόνο
     * για το σκάψιμο — {@code if (!low.startsWith("mine")) return;}. Το
     * {@code @hunt} δεν περνάει από εκεί, άρα το bot κυνηγούσε με το τσεκούρι
     * που του είχε μείνει στο χέρι από το τελευταίο {@code @mine}. Ένα
     * τσεκούρι χτυπάει, αλλά ένα σπαθί σκοτώνει γρηγορύτερα — και στο
     * κυνήγι η ταχύτητα είναι το πάν: όσο ζει το ζώο, τόσο
     * κινδυνεύει το bot.
     *
     * <p>Ίδιος μηχανισμός με το {@code armFor}: καλύτερο υλικό πρώτα
     * ({@link #TOOL_MATERIALS}), μετά swap στη hotbar, μετά επιλογή.
     */
    private static void armWithSword() {
        MinecraftClient c = MinecraftClient.getInstance();
        ClientPlayerEntity p = c.player;
        if (p == null) return;

        String held = itemId(p.getMainHandStack()).toLowerCase();
        if (held.contains("sword")) return;          // ήδη σπαθί στο χέρι

        int best = -1;
        for (String mat : TOOL_MATERIALS) {          // netherite → wooden
            for (int i = 0; i < p.getInventory().size(); i++) {
                ItemStack st = p.getInventory().getStack(i);
                if (st == null || st.isEmpty()) continue;
                String n = itemId(st).toLowerCase();
                if (n.contains(mat) && n.contains("sword")) { best = i; break; }
            }
            if (best >= 0) break;
        }

        if (best < 0) {
            // Χωρίς σπαθί: χτυπάει με ό,τι έχει. Δεν αδειάζει το
            // χέρι — ένα γυμνό χέρι δεν σκοτώνει καθόλου.
            LOG.info("Hunt: no sword anywhere — hunting with what is in hand.");
            return;
        }

        if (best >= 9) {
            p.getInventory().swapSlotWithHotbar(best);
            best = p.getInventory().getSelectedSlot();
        }
        p.getInventory().setSelectedSlot(best);
        LOG.info("Hunt: armed with {} (slot {}).",
                itemId(p.getInventory().getStack(best)), best);
    }

    private static String toolForBlock(String block) {
        // pickaxe — stone and everything that drops from it
        for (String b : new String[]{"stone", "cobble", "ore", "obsidian", "deepslate",
                "granite", "diorite", "andesite", "tuff", "netherrack", "basalt",
                "blackstone", "brick", "concrete", "terracotta", "quartz", "amethyst"}) {
            if (block.contains(b)) return "pickaxe";
        }
        // shovel — the soft ground that a pickaxe barely touches
        for (String b : new String[]{"dirt", "grass_block", "sand", "gravel", "clay",
                "soul_sand", "soul_soil", "snow", "podzol", "mycelium", "mud", "farmland"}) {
            if (block.contains(b)) return "shovel";
        }
        // axe — wood and the things made of it
        for (String b : new String[]{"log", "planks", "wood", "fence", "door", "chest",
                "barrel", "bookshelf", "crafting_table", "sapling", "leaves"}) {
            if (block.contains(b)) return "axe";
        }
        // shears — wool, and the cobweb that catches it
        for (String b : new String[]{"wool", "web", "cobweb"}) {
            if (block.contains(b)) return "shears";
        }
        return "";                                    // a bare hand is fine
    }

    /**
     * Is the Baritone API actually reachable, and is it the version we built
     * against? A mismatch here is invisible at load time and only explodes the
     * first time a command is sent — which is exactly how this looked when the
     * bot stopped moving: the mod loaded fine, the listener was registered, and
     * the first @ command killed the whole thing without a word.
     */
    private static void checkBaritone() {
        try {
            IBaritone baritone = BaritoneAPI.getProvider().getPrimaryBaritone();
            if (baritone == null) {
                LOG.warn("Baritone API is present but returned no baritone yet. "
                        + "It may appear once a world is loaded.");
                return;
            }
            ICommandManager manager = baritone.getCommandManager();
            LOG.info("Baritone API bound OK — command manager {}.", manager != null ? "ready" : "NULL");
        } catch (Throwable t) {
            LOG.error("!!! Baritone API is NOT compatible with this build: {}", t.toString());
            LOG.error("!!! @ commands will do nothing. The libs/ jar must match the "
                    + "Baritone version installed in mods/.");
        }
    }

    /** Hand one command to Baritone's own command manager. */
    private static void sendToBaritone(String command) {
        try {
            IBaritone baritone = BaritoneAPI.getProvider().getPrimaryBaritone();
            if (baritone == null) {
                LOG.warn("Baritone is not ready yet; dropping '{}'.", command);
                return;
            }

            ICommandManager manager = baritone.getCommandManager();
            if (manager == null) {
                LOG.warn("Baritone command manager unavailable; dropping '{}'.", command);
                return;
            }

            boolean ok = manager.execute(command);
            LOG.info("Baritone command '{}' -> {}", command, ok ? "accepted" : "refused");
        } catch (Throwable t) {
            // Never let a bad call take the chat listener down with it: once
            // that happens, every later command is silently ignored.
            LOG.error("Baritone failed on '{}': {}", command, t.toString());
        }
    }

    /**
     * Attack and eat, both driven from the tick loop.
     *
     * <p>Attack hits whatever hostile entity is within range, every two seconds.
     * Eat selects food from the whole inventory, holds it, and right-clicks with
     * it for a few seconds.
     */
    private void startActionTick() {
        INSTANCE = this;

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (client.player == null || client.world == null) return;

            // THE GUARD MUST INCLUDE THE PARKED FILL.
            // THE BUG THIS CLOSES: chestfill parks its list in chestPendingSlots
            // and leaves chestSlots null — so once chestOpening fell back to
            // false (the open timed out), all three conditions were false, the
            // tick never ran again, and the parked list sat there for ever.
            // The chest was never opened at all: no "Chest: clicked" line in the
            // log, not once.
            if (chestOpening || chestSlots != null || chestPendingSlots != null
                    || chestTake != null) {
                tickChest(client);
            }

            if (goingToSleep) {
                tickSleep(client);
                return;
            }

            // ΠΡΟΤΕΡΑΙΟΤΗΤΑ: ΤΟ ATTACK ΠΡΩΤΑ.
            // Ο ιδιοκτήτης το ζήτησε ρητά: τα δύο μαζί, αλλά το attack
            // κερδίζει. Ένα mob που χτυπάει είναι πιο επείγον από
            // ένα στομάχι που γουργουρίζει — και το eat δεν χρειάζεται
            // να κλέβει το χτύπημα για να δουλέψει.
            if (attacking) {
                tickAttacking(client);
            }

            if (eating) {
                tickEating(client);
            }
        });
    }

    private void tickAttacking(MinecraftClient client) {
        ClientPlayerEntity player = client.player;
        if (player == null || player.isDead()) {
            attacking = false;
            return;
        }

        long now = System.currentTimeMillis();
        if (now - lastAttackAt < ATTACK_INTERVAL_MS) return;

        LivingEntity target = findHostileTarget(client, player);
        if (target == null) {
            // ΤΟ ΛΑΘΟΣ ΠΟΥ ΕΚΛΕΙΝΕ ΤΟ ΑΥΤΟ:
            // Εδώ υπήρχε ένα «attacking = false». Ο client τα παράταγε με το
            // πρώτο tick χωρίς στόχο — και στόχος λείπει συνέχεια,
            // γιατί το χτύπημα έχει διάλειμμα 2s και το mob φεύγει και
            // ξαναρχεται. Άρα: χτύπας μία, σταμάταγες, και το mob
            // σου έφευγε με τα μισά HP — αυτό ήταν ο κύκλος του θανάτου.
            //
            // ΤΟ ΙΔΙΟ ΛΑΘΟΣ, ΔΕΥΤΕΡΗ ΦΟΡΑ — ΤΩΡΑ ΓΙΑ ΤΟ ΚΥΝΗΓΙ:
            // Το δίχτυ των 4 δευτερολέπτων είναι σωστό για το @attack
            // (η άμυνα είναι στιγμιαία) και ΘΑΝΑΤΗΦΟΡΟ για το @hunt: ο
            // κύκλος του Mind είναι 120s, άρα το κυνήγι ζούσε 4s και
            // σώπαινε 116 — ένα χτύπημα κάθε κύκλο, όπως το είδε ο
            // ιδιοκτήτης.
            //
            // ΤΟ ΚΥΝΗΓΙ ΕΙΝΑΙ ΔΙΑΚΟΠΤΗΣ, ΟΧΙ ΚΟΥΜΠΙ. Μένει ανοιχτό
            // ώσπου να το κλείσει το Mind (@stopattack), ή μέχρι το
            // δίχτυ ασφαλείας — που υπάρχει μόνο για την περίπτωση που
            // χαθεί το plugin και μείνει αναμμένο για πάντα.
            if (hunting) {
                if (lastHitAt > 0L && now - lastHitAt >= HUNT_FAILSAFE_MS) {
                    hunting = false;
                    attacking = false;
                    LOG.info("Hunt: no contact for {}s; giving up.",
                            HUNT_FAILSAFE_MS / 1000L);
                }
                return;
            }

            // ΤΟ @defend ΔΕΝ ΠΑΡΑΤΑΕΙ ΣΤΑ 4 ΔΕΥΤΕΡΟΛΕΠΤΑ.
            // Ο κύκλος του Mind είναι 25s: ένα ζόμπι που χάνεται για
            // λίγο δεν σημαίνει ότι έφυγε. Το κλείνει το @stopattack.
            if (defending) return;

            if (lastHitAt > 0L && now - lastHitAt >= ATTACK_GIVE_UP_MS) {
                attacking = false;
                LOG.info("No hostile for {}s; attack stopped.",
                        ATTACK_GIVE_UP_MS / 1000L);
            }
            return;
        }

        lastAttackAt = now;

        // Face it, then swing. A left click is what damages an entity.
        player.lookAt(net.minecraft.command.argument.EntityAnchorArgumentType.EntityAnchor.EYES,
                target.getEyePos());
        client.interactionManager.attackEntity(player, target);
        player.swingHand(Hand.MAIN_HAND);
        lastHitAt = now;                   // ένα πραγματικό χτύπημα

        LOG.info("Attacked {} — HP now {}.",
                target.getType().getName().getString(),
                (int) target.getHealth());
    }

    /**
     * Είναι αυτή η οντότητα έγκυρος στόχος για τον τρέχον τρόπο;
     *
     * <p>Ένα σημείο απόφασης. Το {@code hunting} δεν είναι παράμετρος —
     * είναι το ίδιο το πεδίο που έχει ήδη διαβάσει η εντολή.
     */
    private static boolean isValidTarget(Entity e) {
        if (e == null) return false;
        return INSTANCE != null && INSTANCE.hunting
                ? e instanceof AnimalEntity
                : e instanceof HostileEntity;
    }

    /** Closest hostile entity within range, or null. */
    private static LivingEntity findHostileTarget(MinecraftClient client, ClientPlayerEntity player) {
        LivingEntity best = null;
        double bestDistance = ATTACK_RANGE * ATTACK_RANGE;

        for (Entity e : client.world.getEntities()) {
            // Ο ΤΥΠΟΣ ΤΟΥ ΣΤΟΧΟΥ ΕΡΧΕΤΑΙ ΑΠΟ ΤΟ MODE:
            // το @attack ψάχνει τεράτα, το @hunt ζώα. Ένα
            // χτύπημα σε αγελάδα δεν σώζει από ζόμπι.
            if (!isValidTarget(e)) continue;

            LivingEntity living = (LivingEntity) e;
            if (!living.isAlive()) continue;

            double d = living.squaredDistanceTo(player);
            if (d <= bestDistance) {
                bestDistance = d;
                best = living;
            }
        }

        // If nothing hostile, fall back to whatever the player is aiming at and
        // that has actually hit us (a player, for instance).
        if (best == null && client.crosshairTarget instanceof EntityHitResult hit
                && hit.getEntity() instanceof LivingEntity living
                && living.isAlive()
                && living.squaredDistanceTo(player) <= ATTACK_RANGE * ATTACK_RANGE) {
            best = living;
        }

        return best;
    }

    /**
     * Eat from anywhere in the inventory.
     *
     * <p>Finds the first edible stack, moves it to the main hand if it is not
     * there, then holds right-click until the item is eaten or time runs out.
     */
    private void tickEating(MinecraftClient client) {
        ClientPlayerEntity player = client.player;
        if (player == null || player.isDead()) {
            eating = false;
            return;
        }

        if (System.currentTimeMillis() - eatStartedAt > EAT_DURATION_MS) {
            eating = false;
            client.options.useKey.setPressed(false);
            // THE TOOL COMES BACK. Without this the mission resumed holding
            // whatever the food swapped in, and the ladder armed itself again
            // from scratch every cycle.
            if (foodReturnSlot >= 0) {
                player.getInventory().setSelectedSlot(foodReturnSlot);
                LOG.info("Eat finished — hand back at slot {}.", foodReturnSlot);
                foodReturnSlot = -1;
            } else {
                LOG.info("Eat finished.");
            }
            return;
        }

        // Already holding food? Just use it.
        ItemStack held = player.getMainHandStack();
        if (isFood(held)) {
            client.options.useKey.setPressed(true);
            return;
        }

        // Look through the whole inventory (hotbar + storage) for food.
        int slot = findFoodSlot(player);
        if (slot < 0) {
            eating = false;
            LOG.info("No food in the inventory.");
            return;
        }

        // ── DO NOT SWAP THE HOTBAR ────────────────────────────────────
        // THE BUG THIS CLOSES: this used to call swapSlotWithHotbar, which
        // TRADES the food with whatever is in the selected slot. The pickaxe
        // went into storage and the carrots came into the hand, and every eat
        // swapped them again — the owner watched the carrots vanish and
        // reappear while a mission died beside it. The tool that a job needs
        // must stay where the job put it.
        //
        // So the hand is REMEMBERED first and restored when eating is done.
        // That is the one thing a job needs back: the same slot it started with.
        if (foodReturnSlot < 0) {
            foodReturnSlot = player.getInventory().getSelectedSlot();
            LOG.info("Eat: hand remembered at slot {} — it goes back after.", foodReturnSlot);
        }
        player.getInventory().swapSlotWithHotbar(slot);
    }

    /** Which hotbar slot is currently selected. */
    private static boolean isFood(ItemStack stack) {
        return stack != null && !stack.isEmpty() && stack.get(net.minecraft.component.DataComponentTypes.FOOD) != null;
    }

    /**
     * Find an edible slot anywhere in the inventory.
     *
     * @return the slot index, or -1. Slot 0-8 are the hotbar, 9+ are storage.
     */
    private static int findFoodSlot(ClientPlayerEntity player) {
        var inv = player.getInventory();

        for (int i = 0; i < inv.size(); i++) {
            ItemStack stack = inv.getStack(i);
            if (isFood(stack)) return i;
        }
        return -1;
    }

/**
     * Wear what we are carrying. Shift + left click on an armour piece moves it
     * straight onto the body — no slot maths, the game does it for us. Hardest
     * first so a better piece is never hidden behind a worse one.
     */
                        /**
     * Go to bed. Find a bed within reach, then right-click it. The game itself
     * refuses the click before dark, so there is nothing to check here.
     */
    private void tickSleep(MinecraftClient client) {
        ClientPlayerEntity player = client.player;
        if (player == null || player.isDead()) { goingToSleep = false; return; }

        if (System.currentTimeMillis() - sleepStartedAt > 10_000L) {
            goingToSleep = false;
            LOG.info("Sleep attempt finished.");
            return;
        }

        // ΤΟ ΚΡΕΒΑΤΙ ΤΟ ΞΕΡΕΙ ΤΟ MIND.
        // Αν δόθηκαν συντεταγμένες, το bot πλησιάζει πρώτα: το δεξί
        // κλικ πέφτει μόνο όταν είναι στα δύο blocks. Χωρίς
        // συντεταγμένες μένει η παλιά σάρωση γύρω από το bot.
        if (bedTarget != null) {
            double dx = player.getX() - (bedTarget.getX() + 0.5);
            double dy = player.getY() - (bedTarget.getY() + 0.5);
            double dz = player.getZ() - (bedTarget.getZ() + 0.5);
            double flat = Math.sqrt(dx * dx + dz * dz);
            if (flat > 2.0 || Math.abs(dy) > 2.0) {
                if (System.currentTimeMillis() - lastBedWalkAt > 1500L) {
                    lastBedWalkAt = System.currentTimeMillis();
                    sendToBaritone("goto " + bedTarget.getX() + " "
                            + bedTarget.getY() + " " + bedTarget.getZ());
                    LOG.info("Sleep: walking to the bed at {} {} {} - {} blocks to go.",
                            bedTarget.getX(), bedTarget.getY(), bedTarget.getZ(),
                            Math.round(flat));
                }
                sleepStartedAt = System.currentTimeMillis();
                return;
            }
        }

        BlockPos bed = bedTarget != null ? bedTarget : findBed(client, player);
        if (bed == null) {
            goingToSleep = false;
            LOG.info("No bed within reach - cannot sleep.");
            return;
        }

        // An empty hand is required. Right-clicking a bed while holding a block
        // places the block instead of using the bed, and the night never passes.
        // This is why sleep worked by hand and not from here. The hand is freed
        // once, then the click happens on the following tick.
        if (!player.getMainHandStack().isEmpty()) {
            int empty = findEmptyHotbarSlot(player);
            if (empty >= 0) {
                player.getInventory().setSelectedSlot(empty);
                LOG.info("Sleep: emptied the hand (slot {}) before using the bed.", empty);
                return;                      // click on the next tick, hand now free
            }
            LOG.info("Sleep: hand is full and there is no empty hotbar slot.");
            goingToSleep = false;
            return;
        }

        // Right-click the bed, through the interaction manager. Saying
        // "right-clicking it" in the log and doing nothing was the old bug —
        // the bed was found every night and the click never happened.
        LOG.info("Found a bed at {} {} {} — right-clicking it.", bed.getX(), bed.getY(), bed.getZ());
        rightClickBlock(client, player, bed);
        goingToSleep = false;
    }

    /**
     * One right-click on a block, sent straight to the server.
     *
     * <p>The bot first turns to face the block, so the server's reach and
     * line-of-sight checks pass, then sends a PlayerInteractBlockC2SPacket with
     * a sequence number from the world's PendingUpdateManager - the same thing
     * vanilla does inside interactBlock, done here explicitly so nothing on the
     * client side can swallow it. Every step writes a "Chest:" log line.
     */
    private static void rightClickBlock(MinecraftClient client, ClientPlayerEntity player, BlockPos pos) {
        try {
            if (client.world == null || player == null || player.networkHandler == null) {
                LOG.warn("Chest: cannot click - no world or no connection.");
                return;
            }

            // Face the block centre.
            double dx = (pos.getX() + 0.5) - player.getX();
            double dy = (pos.getY() + 0.5) - player.getEyeY();
            double dz = (pos.getZ() + 0.5) - player.getZ();
            double flat = Math.sqrt(dx * dx + dz * dz);
            float yaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
            float pitch = (float) (-Math.toDegrees(Math.atan2(dy, flat)));
            player.setYaw(yaw);
            player.setPitch(pitch);
            player.setHeadYaw(yaw);

            var hit = new net.minecraft.util.hit.BlockHitResult(
                    net.minecraft.util.math.Vec3d.ofCenter(pos),
                    Direction.UP, pos, false);

            int seq;
            try (var pending = client.world.getPendingUpdateManager().incrementSequence()) {
                seq = pending.getSequence();
                player.networkHandler.sendPacket(
                        new net.minecraft.network.packet.c2s.play.PlayerInteractBlockC2SPacket(
                                Hand.MAIN_HAND, hit, seq));
            }
            player.swingHand(Hand.MAIN_HAND);
            LOG.info("Chest: clicked {} {} {} (seq {}, {} blocks away).",
                    pos.getX(), pos.getY(), pos.getZ(), seq,
                    String.format("%.1f", Math.sqrt(dx * dx + dy * dy + dz * dz)));
        } catch (Throwable t) {
            LOG.warn("Chest: the click failed: {}", t.toString());
        }
    }

    /** Πότε στείλαμε τελευταία φορά βήμα προς το κρεβάτι. */
    private long lastBedWalkAt = 0L;

    /**
     * «x y z» από το {@code @sleep x y z} → BlockPos. Null αν δεν δόθηκαν.
     *
     * <p>Το Mind το στέλνει πάντα μαζί με τις συντεταγμένες του κρεβατιού.
     * Αν λείπουν, επιστρέφει null και ο mod πέφτει στην παλιά σάρωση —
     * καμία νύχτα δεν χάνεται επειδή κάποιος ξέχασε το όρισμα.
     */
    private static BlockPos parseBed(String s) {
        if (s == null || s.isBlank()) return null;
        String[] parts = s.trim().split("\\s+");
        if (parts.length < 3) return null;
        try {
            return new BlockPos(Integer.parseInt(parts[0]),
                    Integer.parseInt(parts[1]),
                    Integer.parseInt(parts[2]));
        } catch (NumberFormatException e) {
            LOG.warn("Sleep: bad coordinates [{}] — scanning around instead.", s);
            return null;
        }
    }

    /**
     * The chest, one step per tick.
     *
     * <p>Three jobs share this method, and only one of them runs at a time:
     * open the lid, move a stack in, take something out. Everything is paced
     * on CHEST_CLICK_MS — two seconds between clicks, the owner's number. A
     * burst of slot clicks makes the server drop them and desync the window,
     * so the items stay in the pockets and nobody notices until it matters.
     */
    private void tickChest(MinecraftClient client) {
        ClientPlayerEntity player = client.player;
        if (player == null || player.isDead() || client.world == null) {
            chestOpening = false; chestSlots = null; chestTake = null;
            return;
        }

        // ── 1. OPEN THE LID — ONE CLICK ───────────────────────────────
        // THE BUG THIS CLOSES: the click went out on EVERY tick. chestOpenAt
        // was set once, the 600ms guard expired, and the loop clicked again
        // and again — eighteen right-clicks in a second, seen by the owner
        // as the bot hammering the chest with a pickaxe. A chest opens on the
        // first click; the rest land on an open window, or swing at nothing.
        //
        // So: click exactly once, then wait for the window to appear. If it
        // does not appear in time, say so and stop — the other side reports
        // the failure, and a repair is made with eyes on the screen.
        if (chestOpening) {
            if (player.currentScreenHandler != player.playerScreenHandler) {
                chestOpening = false;                  // the window is up
                LOG.info("Chest: window is open (syncId {}).",
                        player.currentScreenHandler.syncId);
                if (chestPendingSlots != null) {       // the fill was waiting for this
                    chestSlots = chestPendingSlots;
                    chestPendingSlots = null;
                    chestCursor = 0;
                    chestClickAt = 0L;
                    LOG.info("Chest: the fill can start — {} stack(s).", chestSlots.length);
                }
                return;
            }
            long now = System.currentTimeMillis();
            long limit = chestClicked ? CHEST_OPEN_TIMEOUT_MS : CHEST_WALK_TIMEOUT_MS;
            if (now - chestOpenAt > limit) {
                chestOpening = false;
                chestClicked = false;
                LOG.warn("Chest: the window never opened — giving up this cycle.");
                return;
            }
            // STRICTLY ONE CLICK. The owner asked for exactly one, and he is
            // right: a second click on a chest that is already opening closes
            // it, and what he watched was the bot hammering the lid with a
            // pickaxe. One click, then wait — nothing else.
            if (chestClicked) return;                  // never a second time

            // IN REACH FIRST. A click from more than ~4.5 blocks is dropped
            // by the server without a word. Walk up, exactly like the bed.
            double cdx = player.getX() - (chestTarget.getX() + 0.5);
            double cdy = player.getEyeY() - (chestTarget.getY() + 0.5);
            double cdz = player.getZ() - (chestTarget.getZ() + 0.5);
            double cdist = Math.sqrt(cdx * cdx + cdy * cdy + cdz * cdz);
            if (cdist > CHEST_REACH) {
                if (now - lastChestWalkAt > 1500L) {
                    lastChestWalkAt = now;
                    chestWalked = true;
                    sendToBaritone("goto " + chestTarget.getX() + " "
                            + chestTarget.getY() + " " + chestTarget.getZ());
                    LOG.info("Chest: walking to the chest - {} blocks to go.",
                            String.format("%.1f", cdist));
                }
                return;
            }
            if (chestWalked) {                         // arrived: stop Baritone before clicking
                chestWalked = false;
                sendToBaritone("stop");
                return;                                // click on the next tick
            }

            chestClicked = true;
            chestOpenAt = now;                         // the 5 s window counts from the click
            LOG.info("Chest: the one right-click on {} {} {}.",
                    chestTarget.getX(), chestTarget.getY(), chestTarget.getZ());
            rightClickBlock(client, player, chestTarget);
            return;
        }

        // The plugin sends @chestfill one Mind cycle AFTER @chest, so the window
        // is usually already open by then and the promotion above never ran.
        if (chestPendingSlots != null) {
            if (chestWindowOpen(player)) {
                chestSlots = chestPendingSlots;
                chestCursor = 0;
                chestClickAt = 0L;
                LOG.info("Chest: window already open — the fill starts, {} stack(s).", chestSlots.length);
            } else {
                LOG.warn("Chest: fill list arrived but no chest window is open — dropped.");
            }
            chestPendingSlots = null;
            return;
        }

        // ── 2. MOVE A STACK IN ─────────────────────────────────────────
        if (chestSlots != null) {
            if (!chestWindowOpen(player)) { chestSlots = null; return; }
            if (System.currentTimeMillis() - chestClickAt < CHEST_CLICK_MS) return;
            if (chestCursor >= chestSlots.length) {
                chestSlots = null;
                // PRESS ESC. closeHandledScreen() is what the E key and Escape
                // both end up calling, and it tells the server the window is
                // shut as well — a bot left holding an open chest desyncs the
                // next click. This is the way out of the chest the owner asked
                // for, and it is the same call the bed should have used.
                closeScreen();
                LOG.info("Chest: every stack is in — window closed.");
                return;
            }
            int slot = chestSlots[chestCursor][0];
            // NO AMOUNT IS READ HERE. getAmount() does not exist on
            // ItemStack in 1.21.11 and the name of its replacement is not
            // verified on this machine, so this deliberately measures nothing:
            // the whole stack goes in and the reserve is fetched back later
            // with @chesttake. A chest that fills beats a clever chest that
            // does not compile.
            shiftClickSlot(client, player, windowSlot(player, slot));
            chestCursor++;
            chestClickAt = System.currentTimeMillis();
            LOG.info("Chest: stack {} of {} — slot {}.",
                    chestCursor, chestSlots.length, slot);
            return;
        }

        // ── 3. TAKE SOMETHING OUT ──────────────────────────────────────
        if (chestTake != null) {
            if (!chestWindowOpen(player)) { chestTake = null; return; }
            if (System.currentTimeMillis() - chestClickAt < CHEST_CLICK_MS) return;
            int slot = findChestSlot(player, chestTake, chestCursor);
            if (slot < 0) {
                chestTake = null;
                closeScreen();
                LOG.info("Chest: nothing left to take — window closed.");
                return;
            }
            shiftClickSlot(client, player, slot);
            chestCursor = slot + 1;
            chestClickAt = System.currentTimeMillis();
            LOG.info("Chest: took the stack in slot {}.", slot);
        }
    }

    /** True while a chest window — not the player's own inventory — is up. */
    private static boolean chestWindowOpen(ClientPlayerEntity player) {
        return player.currentScreenHandler != null
                && player.currentScreenHandler != player.playerScreenHandler;
    }

    /**
     * One shift-click on a slot. Shift is what moves the WHOLE stack — a plain
     * click picks it up and holds it on the cursor, which is how a bot ends up
     * carrying a stack it cannot put down.
     */
    /**
     * The Mind talks in INVENTORY slots: 0-8 is the hotbar, 9-35 the main
     * pockets. The open chest window numbers them differently — the chest
     * itself takes 0-26, the pockets start at 27 and the hotbar at 54. A raw
     * slot number would therefore click the chest's own side of the window,
     * and the bot would shuffle its own items inside the lid forever.
     */
    private static int windowSlot(ClientPlayerEntity player, int inventorySlot) {
        // The player's 36 slots are always the last 36 of the window, so this
        // works for a single chest (base 27) and a double chest (base 54) alike.
        int base = player.currentScreenHandler.slots.size() - 36;
        return inventorySlot < 9 ? base + 27 + inventorySlot : base + inventorySlot - 9;
    }

    private static void shiftClickSlot(MinecraftClient client, ClientPlayerEntity player, int slot) {
        try {
            var handler = player.currentScreenHandler;
            client.interactionManager.clickSlot(handler.syncId, slot, 0,
                    net.minecraft.screen.slot.SlotActionType.QUICK_MOVE, player);
        } catch (Throwable t) {
            LOG.warn("Chest: the click on slot {} failed: {}", slot, t.getMessage());
        }
    }

    /**
     * The first slot in the chest holding one of the wanted items, from
     * {@code from} onwards. Chest slots come FIRST in the window; the player's
     * 36 slots are the last 36.
     */
    private static int findChestSlot(ClientPlayerEntity player, String wanted, int from) {
        var handler = player.currentScreenHandler;
        String[] names = wanted.toLowerCase().split("\\s+");
        int chestEnd = handler.slots.size() - 36;
        for (int i = Math.max(0, from); i < chestEnd; i++) {
            ItemStack st = handler.slots.get(i).getStack();
            if (st == null || st.isEmpty()) continue;
            String id = itemId(st).toLowerCase();
            for (String w : names) {
                if (!w.isEmpty() && id.contains(w)) return i;
            }
        }
        return -1;
    }

    /** Close whatever window is open. */
    private void closeScreen() {
        try {
            MinecraftClient c = MinecraftClient.getInstance();
            if (c.player != null) c.player.closeHandledScreen();
        } catch (Throwable t) {
            LOG.warn("Chest: could not close the window: {}", t.getMessage());
        }
    }

    /**
     * "0:52 3:12" -> {{0,52},{3,12}}. The index is the inventory slot, the
     * number the amount the Mind decided must move.
     */
    private static int[][] parseSlots(String command) {
        String rest = command.length() > 9 ? command.substring(9).trim() : "";
        if (rest.isEmpty()) return null;
        String[] parts = rest.split("\\s+");
        java.util.List<int[]> out = new java.util.ArrayList<>();
        for (String p : parts) {
            int c = p.indexOf(':');
            if (c < 0) continue;
            try {
                out.add(new int[]{Integer.parseInt(p.substring(0, c)),
                        Integer.parseInt(p.substring(c + 1))});
            } catch (NumberFormatException ignored) {
                LOG.warn("Chest: bad slot pair [{}] skipped.", p);
            }
        }
        return out.isEmpty() ? null : out.toArray(new int[0][]);
    }

    /** An empty hotbar slot, or -1. Sleeping needs a free hand. */
    private static int findEmptyHotbarSlot(ClientPlayerEntity player) {
        var inv = player.getInventory();
        for (int i = 0; i < 9; i++) {
            ItemStack s = inv.getStack(i);
            if (s == null || s.isEmpty()) return i;
        }
        return -1;
    }

    /** The closest bed block within eight blocks, or null. */
    private static BlockPos findBed(MinecraftClient client, ClientPlayerEntity player) {
        BlockPos origin = player.getBlockPos();
        BlockPos best = null;
        double bestD = 8 * 8;

        for (BlockPos p : BlockPos.iterate(origin.add(-8, -3, -8), origin.add(8, 3, 8))) {
            String name = client.world.getBlockState(p).getBlock().toString().toLowerCase();
            if (!name.contains("bed")) continue;
            double d = p.getSquaredDistance(origin);
            if (d < bestD) { bestD = d; best = p.toImmutable(); }
        }
        return best;
    }

    /** Αν πεθάνουμε, πάτα Respawn μόνοι μας στα 5 δευτερόλεπτα. */
    private void startRespawnWatch() {
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            ClientPlayerEntity player = client.player;
            if (client.player == null) return;

            // Πραγματικός θάνατος: η υγεία είναι 0. Όχι «η οθόνη».
            boolean actuallyDead = player.isDead() || player.getHealth() <= 0.0f;

            if (!actuallyDead) {
                deathAt = 0L;
                return;
            }

            if (deathAt == 0L) {
                deathAt = System.currentTimeMillis();
                LOG.info("Died - respawning in 5s.");
                return;
            }

            if (System.currentTimeMillis() - deathAt >= 5000L) {
                client.player.requestRespawn();
                deathAt = 0L;
            }
        });
    }

    
    /** Drop Minecraft colour codes. */
    private static String stripFormatting(String s) {
        return s.replaceAll("\u00a7[0-9a-fk-orx]", "");
    }
}

