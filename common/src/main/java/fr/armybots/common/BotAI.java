package fr.armybots.common;

import fr.armybots.core.*;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/** Cerveau d'un bot : appelé à chaque tick. */
final class BotAI {
    private final Random random = new Random();
    private final Deque<Vec3> seen = new ArrayDeque<>(); // positions passées de la cible (temps de réaction)
    ServerPlayer target;
    private double yawError, pitchError, charge = .9;
    private boolean wantCrit, blocking, eating, drawing, guarding, willGuard;
    private int blockTicks, wtapTicks, totemWait, critTicks, throwCooldown, fidgetIn;
    private int threatTicks, detourTicks, pauseTicks, startDelay;
    private float detour; // angle d'approche propre à ce bot
    private long knownOrder = -1;
    private int flankTicks, reflankIn;
    private double flankAngle, flankRadius;
    private ServerPlayer flankTarget;
    private double[] roamTo;
    private int roamPause, stuck;
    private final Tactics tactics = new Tactics();
    private final Aerial aerial = new Aerial();

    /** Arrête immédiatement toute action. */
    void release(BotPlayer bot) {
        bot.zza = 0; bot.xxa = 0;
        bot.setJumping(false); bot.setSprinting(false); bot.setShiftKeyDown(false);
        if (bot.isUsingItem()) bot.stopUsingItem();
        blocking = eating = drawing = guarding = wantCrit = false;
        aerial.reset(bot);
        tactics.reset();
        target = null;
        flankTarget = null;
        roamTo = null;
        seen.clear();
    }

    void tick(ArmyManager manager, Army army, Army.Bot self) {
        BotPlayer bot = self.player;
        SkillProfile skill = self.skill;
        bot.zza = 0; bot.xxa = 0;
        bot.setJumping(false);
        if (army.order == Army.Order.STOP) return;
        refillTotem(bot, skill);
        if (manager.tick - army.orderTick < skill.reactionTicks()) return; // entend l'ordre avec retard

        if (knownOrder != army.orderTick) {
            knownOrder = army.orderTick;
            startDelay = random.nextInt(4 + (int) ((1 - self.personality.aggression()) * 40));
        }
        if (defend(army, self)) return;
        switch (army.order) {
            case ATTACK -> fight(manager, army, self);
            case REFORM -> goHome(self);
            case HOLD -> idle(self);
            case ROAM -> roam(manager, army, self);
            default -> {}
        }
    }

    private void goHome(Army.Bot self) {
        BotPlayer bot = self.player;
        double dx = self.home.x - bot.getX(), dz = self.home.z - bot.getZ();
        double dist = Math.hypot(dx, dz);
        if (dist < .4) { bot.setSprinting(false); idle(self); return; }
        turn(bot, (float) Math.toDegrees(Math.atan2(-dx, dz)), 0, 30);
        move(bot, dist < 1.5 ? .4f : 1, 0);
        bot.setSprinting(dist > 4);
    }

    private void idle(Army.Bot self) {
        BotPlayer bot = self.player;
        bot.setSprinting(false);
        if (fidgetIn-- > 0) {
            if (fidgetIn == 4) bot.setShiftKeyDown(false);
            return;
        }
        fidgetIn = 15 + random.nextInt(30 + (int) ((1 - self.personality.fidget()) * 150));
        switch (random.nextInt(5)) {
            case 0 -> { if (bot.onGround()) bot.setJumping(true); }
            case 1 -> bot.setShiftKeyDown(true);
            case 2 -> bot.swing(InteractionHand.MAIN_HAND);
            default -> turn(bot, self.homeYaw + random.nextInt(91) - 45, random.nextInt(31) - 15, 60);
        }
    }

    private void chooseTarget(ArmyManager manager, Army army, BotPlayer bot) {
        Map<ServerPlayer, Integer> crowd = new HashMap<>();
        for (Army.Bot b : army.bots) if (b.ai.target != null && b.player != bot) crowd.merge(b.ai.target, 1, Integer::sum);
        ServerPlayer best = null;
        double bestScore = Double.MAX_VALUE;
        for (UUID id : army.targets) {
            ServerPlayer p = army.level.getServer().getPlayerList().getPlayer(id);
            if (p == null || !valid(bot, p)) continue;
            // Pénalise les cibles déjà très entourées
            double score = bot.distanceTo(p) + 4 * crowd.getOrDefault(p, 0) + random.nextDouble() * 3;
            if (p == target) score -= 4;
            if (score < bestScore) { bestScore = score; best = p; }
        }
        if (best != target) seen.clear();
        target = best;
    }

    private static boolean valid(BotPlayer bot, ServerPlayer p) {
        return p != bot && p.isAlive() && !p.isRemoved() && p.level() == bot.level() && !p.isCreative() && !p.isSpectator();
    }

    private void fight(ArmyManager manager, Army army, Army.Bot self) {
        BotPlayer bot = self.player;
        SkillProfile skill = self.skill;
        if (target == null || !valid(bot, target) || (manager.tick + bot.getId()) % 20 == 0) chooseTarget(manager, army, bot);
        if (target == null) { release(bot); idle(self); return; }

        // Le bot voit la cible avec un retard ; les bons joueurs compensent par anticipation
        seen.addLast(target.position());
        while (seen.size() > skill.reactionTicks() + 1) seen.removeFirst();
        Vec3 old = seen.peekFirst(), now = seen.peekLast();
        Vec3 aim = old.add(now.subtract(old).scale(skill.prediction()));
        double dist = bot.distanceTo(target);

        if ((manager.tick + bot.getId()) % 6 == 0) {
            yawError = random.nextGaussian() * skill.aimErrorDeg() * .5;
            pitchError = random.nextGaussian() * skill.aimErrorDeg() * .3;
        }
        Vec3 eye = bot.getEyePosition();
        double dx = aim.x - eye.x, dz = aim.z - eye.z, flat = Math.hypot(dx, dz);
        double aimY = aim.y + target.getBbHeight() * .7;
        if (drawing) aimY += .025 * Math.pow(dist / 2.8, 2); // compense la chute de la flèche
        float yaw = (float) (Math.toDegrees(Math.atan2(-dx, dz)) + yawError);
        float pitch = (float) (-Math.toDegrees(Math.atan2(aimY - eye.y, flat)) + pitchError);
        turn(bot, yaw, pitch, (float) skill.turnDegPerTick());

        if (startDelay > 0) { startDelay--; return; }
        // En l'air, rien n'interrompt l'attaque à la masse
        if (aerial.phase != Aerial.Phase.NONE && aerial.tick(army.kit, self, target)) return;
        boolean webs = army.kit == Kit.UHC || army.kit == Kit.DIA_SMP || army.kit == Kit.NETH_SMP;
        if (webs && tactics.water(manager, army, self)) return;
        if (eat(self, dist)) return;
        if (army.kit == Kit.DIA_SMP || army.kit == Kit.NETH_SMP) healPotion(self);
        if (shoot(army.kit, self, dist)) return;
        if ((army.kit == Kit.MACE || army.kit == Kit.ELYTRA_MACE) && aerial.tick(army.kit, self, target)) {
            stopBlocking(bot);
            return;
        }
        movement(army, self, dist);
        if (army.kit == Kit.CRYSTAL && tactics.explosives(manager, army, self, target)) {
            stopBlocking(bot);
            return;
        }
        if (webs && tactics.web(manager, army, self, target)) return;
        melee(army.kit, self, dist);
    }

    /** Menace venant d'en haut (masse ou élytres) : lever le bouclier en regardant l'attaquant. */
    private boolean defend(Army army, Army.Bot self) {
        BotPlayer bot = self.player;
        if (aerial.phase != Aerial.Phase.NONE) return false;
        ServerPlayer threat = null;
        for (ServerPlayer p : army.level.players()) {
            if (p == bot || p.isSpectator() || p.isCreative() && p.onGround() || !p.isAlive()) continue;
            if (p.getTeam() != null && p.getTeam() == bot.getTeam()) continue;
            double dx = p.getX() - bot.getX(), dz = p.getZ() - bot.getZ(), dy = p.getY() - bot.getY();
            if (dy > 2 && dy < 40 && dx * dx + dz * dz < 64 && !p.onGround()
                    && (p.getMainHandItem().is(Items.MACE) || p.isFallFlying())) { threat = p; break; }
        }
        if (threat == null) {
            threatTicks = 0;
            if (guarding) {
                guarding = false;
                stopBlocking(bot);
                swapOffhand(bot, Items.TOTEM_OF_UNDYING);
            }
            return false;
        }
        if (++threatTicks <= self.skill.reactionTicks()) return false;
        // Décidé une seule fois par menace : les débutants ne réagissent pas toujours
        if (threatTicks == self.skill.reactionTicks() + 1) willGuard = random.nextDouble() < .15 + self.skill.shieldChance();
        if (!willGuard) return false;
        if (!guarding) {
            if (!bot.getOffhandItem().is(Items.SHIELD)) swapOffhand(bot, Items.SHIELD);
            if (!bot.getOffhandItem().is(Items.SHIELD) || bot.getCooldowns().isOnCooldown(bot.getOffhandItem())) return false;
            if (bot.isUsingItem()) bot.stopUsingItem();
            eating = drawing = false;
            bot.startUsingItem(InteractionHand.OFF_HAND);
            blocking = guarding = true;
            blockTicks = 0;
        }
        Actions.look(bot, threat.getEyePosition());
        move(bot, 0, self.personality.strafeLeft() ? .8f : -.8f);
        return true;
    }

    private static void swapOffhand(BotPlayer bot, net.minecraft.world.item.Item wanted) {
        int slot = Actions.find(bot, wanted);
        if (slot < 0) return;
        var inv = bot.getInventory();
        var next = inv.getItem(slot);
        inv.setItem(slot, bot.getOffhandItem());
        bot.setItemSlot(EquipmentSlot.OFFHAND, next);
    }

    /** Déplacement dans une direction du monde, sans quitter la cible des yeux. */
    private void steer(BotPlayer bot, double direction, float speed) {
        double rel = Math.toRadians(Mth.wrapDegrees((float) direction - bot.getYRot()));
        move(bot, (float) Math.cos(rel) * speed, (float) -Math.sin(rel) * speed);
    }

    private void movement(Army army, Army.Bot self, double dist) {
        BotPlayer bot = self.player;
        SkillProfile skill = self.skill;
        // Au plus 4 attaquants au contact : les autres tournent autour
        int closer = 0;
        float allyPush = 0;
        for (Army.Bot other : army.bots) {
            if (other == self || !other.alive()) continue;
            if (other.ai.target == target && other.player.distanceTo(target) < dist) closer++;
            double dx = other.player.getX() - bot.getX(), dz = other.player.getZ() - bot.getZ();
            if (dx * dx + dz * dz < 1.2) {
                double rad = Math.toRadians(bot.getYRot());
                allyPush += (dx * -Math.cos(rad) + dz * -Math.sin(rad)) > 0 ? -.6f : .6f;
            }
        }
        boolean waiting = closer >= 4 && dist < 6;
        double wanted = waiting ? 4.5 : 2.6;
        float forward = dist > wanted ? 1 : dist < wanted - .8 ? -1 : 0;
        float strafe = 0;
        if (dist < 6 && (waiting || random.nextDouble() < skill.strafeChance())) {
            boolean flip = (bot.tickCount / (15 + (int) (self.personality.discipline() * 20))) % 2 == 0;
            strafe = (self.personality.strafeLeft() ^ flip) ? .9f : -.9f;
        }
        if (wtapTicks > 0) { wtapTicks--; forward = 0; }
        // Chacun contourne la cible par son propre point, puis charge
        if (flankTarget != target || --reflankIn <= 0) {
            flankTarget = target;
            reflankIn = 120 + random.nextInt(160);
            double bearing = Math.atan2(bot.getZ() - target.getZ(), bot.getX() - target.getX());
            flankAngle = bearing + (random.nextDouble() - .5) * Math.PI * 1.6; // jusqu'à ±144°
            flankRadius = 4 + random.nextDouble() * Math.min(dist * .8, 14);
            flankTicks = 30 + random.nextInt(90);
        }
        // Répulsion entre alliés pour casser les paquets
        double sx = 0, sz = 0;
        for (Army.Bot other : army.bots) {
            if (other == self || !other.alive()) continue;
            double dx = bot.getX() - other.player.getX(), dz = bot.getZ() - other.player.getZ(), d = Math.hypot(dx, dz);
            if (d < 3.5 && d > .01) { sx += dx / d * (3.5 - d) / 3.5; sz += dz / d * (3.5 - d) / 3.5; }
        }
        boolean flanking = flankTicks > 0 && dist > 4;
        if (flanking) flankTicks--;
        if (flanking || dist > 5) {
            double gx = target.getX() + (flanking ? Math.cos(flankAngle) * flankRadius : 0);
            double gz = target.getZ() + (flanking ? Math.sin(flankAngle) * flankRadius : 0);
            double dx = gx - bot.getX(), dz = gz - bot.getZ(), d = Math.hypot(dx, dz);
            if (flanking && d < 2.5) flankTicks = 0;
            double wobble = Math.sin((bot.tickCount + bot.getId() * 17) / 9.0) * .45;
            double vx = dx / (d + .01) - dz / (d + .01) * wobble + sx * 1.8;
            double vz = dz / (d + .01) + dx / (d + .01) * wobble + sz * 1.8;
            double direction = Math.toDegrees(Math.atan2(-vx, vz));
            // Loin : on regarde où l'on court, comme un joueur
            if (dist > 8) turn(bot, (float) direction, 5, (float) self.skill.turnDegPerTick());
            steer(bot, direction, 1);
            bot.setSprinting(bot.zza > .5f && !blocking && (self.personality.aggression() > .2 || dist > 12));
            if (bot.onGround() && random.nextDouble() < .02 + self.skill.level() / 1500.0) bot.setJumping(true);
        } else {
            move(bot, forward, Mth.clamp(strafe + allyPush, -1, 1));
            bot.setSprinting(forward > 0 && !blocking && wtapTicks == 0 && !wantCrit);
            if (bot.onGround() && random.nextDouble() < .015) bot.setJumping(true);
        }
    }

    /** Balade : destinations au hasard, sans jamais former de groupe de plus de 3. */
    private void roam(ArmyManager manager, Army army, Army.Bot self) {
        BotPlayer bot = self.player;
        List<double[]> others = new ArrayList<>(), taken = new ArrayList<>();
        int total = 0;
        double cx = 0, cz = 0;
        for (Army.Bot b : army.bots) { cx += b.home.x / army.bots.size(); cz += b.home.z / army.bots.size(); }
        for (Army a : manager.armies.values()) {
            for (Army.Bot b : a.bots) {
                if (!b.alive()) continue;
                total++;
                if (b == self) continue;
                others.add(new double[] {b.player.getX(), b.player.getZ()});
                if (b.ai.roamTo != null) taken.add(b.ai.roamTo);
            }
        }
        if (roamTo == null || Math.hypot(roamTo[0] - bot.getX(), roamTo[1] - bot.getZ()) < 2 || stuck > 30) {
            if (roamTo != null && stuck <= 30) roamPause = random.nextInt(80);
            roamTo = Spacing.destination(random, cx, cz, Spacing.radius(total), taken);
            stuck = 0;
        }
        boolean crowded = others.stream().filter(o -> Math.hypot(o[0] - bot.getX(), o[1] - bot.getZ()) < 7.5).count() >= 2;
        if (roamPause > 0 && !crowded) { roamPause--; idle(self); return; }
        double[] dir = Spacing.steer(bot.getX(), bot.getZ(), others, roamTo);
        if (dir == null) { idle(self); return; }
        bot.setShiftKeyDown(false);
        turn(bot, (float) Math.toDegrees(Math.atan2(-dir[0], dir[1])), 5, 20);
        move(bot, 1, 0);
        stuck = bot.zza == 0 || bot.horizontalCollision ? stuck + 1 : 0;
        bot.setSprinting(crowded || self.personality.aggression() > .75);
    }

    /** Avance sauf si le vide est devant ; saute par-dessus les obstacles. */
    private void move(BotPlayer bot, float forward, float strafe) {
        double rad = Math.toRadians(bot.getYRot());
        double x = -Math.sin(rad) * forward + Math.cos(rad) * strafe, z = Math.cos(rad) * forward + Math.sin(rad) * strafe;
        double len = Math.hypot(x, z);
        if (len > 0 && bot.onGround()) {
            BlockPos ahead = BlockPos.containing(bot.getX() + x / len, bot.getY() - 1, bot.getZ() + z / len);
            boolean cliff = true;
            for (int i = 0; i < 4 && cliff; i++) cliff = bot.level().getBlockState(ahead.below(i)).isAir();
            if (cliff) return;
        }
        bot.zza = forward;
        bot.xxa = strafe;
        if (len > 0 && (bot.horizontalCollision || bot.isInWater())) bot.setJumping(true);
    }

    private void melee(Kit kit, Army.Bot self, double dist) {
        BotPlayer bot = self.player;
        SkillProfile skill = self.skill;

        // Bouclier
        if (blockTicks > 0 && --blockTicks == 0) stopBlocking(bot);
        if (!blocking && dist < 4 && bot.getOffhandItem().is(Items.SHIELD) && !bot.getCooldowns().isOnCooldown(bot.getOffhandItem())
                && bot.getAttackStrengthScale(.5f) < .5f && random.nextDouble() < skill.shieldChance() * .1) {
            bot.startUsingItem(InteractionHand.OFF_HAND);
            blocking = true;
            blockTicks = 8 + random.nextInt(12);
        }

        // Arme au sol, ou hache contre un bouclier levé
        boolean useAxe = target.isBlocking() && kit != Kit.AXE && random.nextDouble() < skill.level() / 100.0;
        var axe = Actions.find(bot, Items.NETHERITE_AXE) >= 0 ? Items.NETHERITE_AXE : Items.DIAMOND_AXE;
        if (!(useAxe && Actions.hold(bot, axe))) select(bot, 0);
        if (dist > 4 || bot.getAttackStrengthScale(.5f) < charge) return;
        if (critTicks > 0) critTicks--;
        if (!wantCrit && bot.onGround() && random.nextDouble() < skill.critChance() * .6) { wantCrit = true; critTicks = 14; }
        if (wantCrit) {
            if (bot.onGround() && critTicks > 10) { bot.setJumping(true); bot.setSprinting(false); return; }
            if (bot.getDeltaMovement().y >= 0 && critTicks > 0) return; // attend la retombée
        }
        if (inReach(bot) && bot.hasLineOfSight(target)) attack(bot, skill);
    }

    private boolean inReach(BotPlayer bot) {
        Vec3 eye = bot.getEyePosition();
        AABB box = target.getBoundingBox().inflate(.1);
        return box.contains(eye) || box.clip(eye, eye.add(bot.getViewVector(1).scale(3.0))).isPresent();
    }

    private void attack(BotPlayer bot, SkillProfile skill) {
        stopBlocking(bot);
        bot.attack(target);
        bot.swing(InteractionHand.MAIN_HAND);
        bot.resetAttackStrengthTicker();
        wantCrit = false;
        // Les débutants frappent avant que l'arme soit rechargée
        charge = random.nextDouble() < skill.chargedChance() ? .95 : .2 + random.nextDouble() * .6;
        if (random.nextDouble() < skill.wtapChance()) wtapTicks = 3;
    }

    private void stopBlocking(BotPlayer bot) {
        if (blocking) { bot.stopUsingItem(); blocking = false; }
    }

    private boolean shoot(Kit kit, Army.Bot self, double dist) {
        BotPlayer bot = self.player;
        boolean hasBow = Actions.find(bot, Items.BOW) >= 0 && Actions.find(bot, Items.ARROW) >= 0;
        boolean should = hasBow && dist > (kit == Kit.BOW ? 4 : 12) && dist < 45;
        if (!should) {
            if (drawing) { bot.stopUsingItem(); drawing = false; }
            return false;
        }
        stopBlocking(bot);
        Actions.hold(bot, Items.BOW);
        bot.setSprinting(false);
        if (!drawing) { bot.startUsingItem(InteractionHand.MAIN_HAND); drawing = true; }
        else if (bot.getTicksUsingItem() >= 8 + self.skill.level() * 14 / 100) { bot.releaseUsingItem(); drawing = false; }
        move(bot, dist < 10 ? -1 : kit == Kit.BOW && dist < 25 ? 0 : 1, self.personality.strafeLeft() ? .5f : -.5f);
        return true;
    }

    private boolean eat(Army.Bot self, double dist) {
        BotPlayer bot = self.player;
        if (eating) {
            if (bot.isUsingItem()) {
                // Reculer en mangeant
                if (dist < 6) move(bot, -1, 0);
                return true;
            }
            eating = false;
        }
        if (bot.getHealth() > self.personality.healThreshold() || Actions.find(bot, Items.GOLDEN_APPLE) < 0
                || random.nextDouble() > self.skill.level() / 100.0 * .3) return false;
        stopBlocking(bot);
        if (drawing) { bot.stopUsingItem(); drawing = false; }
        Actions.hold(bot, Items.GOLDEN_APPLE);
        bot.setSprinting(false);
        bot.startUsingItem(InteractionHand.MAIN_HAND);
        eating = true;
        return true;
    }

    private void healPotion(Army.Bot self) {
        BotPlayer bot = self.player;
        if (throwCooldown > 0) { throwCooldown--; return; }
        if (bot.getHealth() > self.personality.healThreshold() + 2 || random.nextDouble() > self.skill.level() / 100.0 * .4) return;
        if (!Actions.hold(bot, Items.SPLASH_POTION)) return;
        stopBlocking(bot);
        bot.setXRot(90);
        Actions.use(bot);
        throwCooldown = 30;
    }

    private void refillTotem(BotPlayer bot, SkillProfile skill) {
        if (!bot.getOffhandItem().isEmpty()) { totemWait = 0; return; }
        var inv = bot.getInventory();
        for (int i = 9; i < 36; i++) {
            if (!inv.getItem(i).is(Items.TOTEM_OF_UNDYING)) continue;
            if (++totemWait >= skill.totemDelayTicks()) {
                bot.setItemSlot(EquipmentSlot.OFFHAND, inv.getItem(i).copy());
                inv.getItem(i).setCount(0);
                totemWait = 0;
            }
            return;
        }
    }

    private static void select(BotPlayer bot, int slot) {
        if (bot.getInventory().getSelectedSlot() != slot) bot.getInventory().setSelectedSlot(slot);
    }

    private static void turn(BotPlayer bot, float yaw, float pitch, float max) {
        float newYaw = bot.getYRot() + Mth.clamp(Mth.wrapDegrees(yaw - bot.getYRot()), -max, max);
        bot.setYRot(newYaw);
        bot.setYHeadRot(newYaw);
        bot.setXRot(Mth.clamp(bot.getXRot() + Mth.clamp(pitch - bot.getXRot(), -max, max), -90, 90));
    }
}
