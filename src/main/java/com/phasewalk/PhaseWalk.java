package com.phasewalk;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

public class PhaseWalk implements ModInitializer {
	private static final int FLAGS = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE;

	private static class Moved {
		ServerLevel level;
		BlockState state;
		FallingBlockEntity entity;
		Vec3 aside;
		int closing;
	}

	private static final Map<BlockPos, Moved> MOVED = new HashMap<>();

	private static final Set<UUID> OFF = new HashSet<>();

	@Override
	public void onInitialize() {
		PayloadTypeRegistry.serverboundPlay().register(TogglePayload.TYPE, TogglePayload.CODEC);
		ServerPlayNetworking.registerGlobalReceiver(TogglePayload.TYPE, (payload, context) -> {
			ServerPlayer player = context.player();
			boolean on = OFF.remove(player.getUUID());
			if (!on) OFF.add(player.getUUID());
			player.sendOverlayMessage(Component.literal("Phase Walk: " + (on ? "ON" : "OFF")));
		});

		ServerTickEvents.END_SERVER_TICK.register(PhaseWalk::tick);
		// put every block back before the world is saved
		ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
			MOVED.forEach(PhaseWalk::restore);
			MOVED.clear();
		});
	}

	// the space in front of the player (never the floor)
	private static AABB ahead(ServerPlayer player, double distance) {
		Vec3 look = Vec3.directionFromRotation(0, player.getYRot());
		AABB box = player.getBoundingBox();
		return new AABB(box.minX, box.minY + 0.1, box.minZ, box.maxX, box.maxY + 0.2, box.maxZ)
				.expandTowards(look.x * distance, 0, look.z * distance)
				.inflate(0.3, 0, 0.3);
	}

	private static void tick(MinecraftServer server) {
		for (ServerPlayer player : server.getPlayerList().getPlayers()) {
			// works while walking forward; hold Shift to turn it off
			if (player.isSpectator() || player.isShiftKeyDown() || !player.getLastClientInput().forward()
					|| OFF.contains(player.getUUID())) continue;
			open(player);
		}

		Iterator<Map.Entry<BlockPos, Moved>> it = MOVED.entrySet().iterator();
		while (it.hasNext()) {
			Map.Entry<BlockPos, Moved> entry = it.next();
			BlockPos pos = entry.getKey();
			Moved m = entry.getValue();

			boolean near = false;
			for (ServerPlayer player : server.getPlayerList().getPlayers()) {
				if (player.level() == m.level && ahead(player, 2.5).inflate(0.6).intersects(new AABB(pos))) near = true;
			}
			m.closing = near ? 0 : m.closing + 1;

			Vec3 home = Vec3.atBottomCenterOf(pos);
			Vec3 goal = m.closing > 0 ? home : m.aside;
			m.entity.time = 1; // stops the flying block from expiring
			m.entity.setDeltaMovement(goal.subtract(m.entity.position()).scale(0.35));

			if (m.closing > 12) {
				restore(pos, m);
				it.remove();
			} else if (m.entity.tickCount % 3 == 0) {
				Vec3 p = m.entity.position();
				m.level.sendParticles(ParticleTypes.SOUL_FIRE_FLAME, p.x, p.y + 0.5, p.z, 4, 0.4, 0.4, 0.4, 0.01);
			}
		}
	}

	private static void open(ServerPlayer player) {
		ServerLevel level = player.level();
		AABB box = ahead(player, 1.8);
		Vec3 look = Vec3.directionFromRotation(0, player.getYRot());
		Vec3 right = new Vec3(-look.z, 0, look.x);

		for (BlockPos p : BlockPos.betweenClosed(BlockPos.containing(box.minX, box.minY, box.minZ),
				BlockPos.containing(box.maxX, box.maxY, box.maxZ))) {
			BlockState state = level.getBlockState(p);
			// skip air, water, plants, bedrock and chests
			if (state.isAir() || state.getCollisionShape(level, p).isEmpty()
					|| state.getDestroySpeed(level, p) < 0 || state.hasBlockEntity()) continue;

			BlockPos pos = p.immutable();
			Moved m = new Moved();
			m.level = level;
			m.state = state;
			level.setBlock(pos, Blocks.AIR.defaultBlockState(), FLAGS);
			m.entity = FallingBlockEntity.fall(level, pos, state);
			m.entity.setNoGravity(true);
			m.entity.noPhysics = true;

			Vec3 home = Vec3.atBottomCenterOf(pos);
			// head-height blocks fly up, the others slide to their side
			double side = home.subtract(player.position()).dot(right) >= 0 ? 1.6 : -1.6;
			m.aside = pos.getY() > player.getBlockY() ? home.add(0, 1.6, 0) : home.add(right.scale(side));
			MOVED.put(pos, m);
		}
	}

	private static void restore(BlockPos pos, Moved m) {
		m.entity.discard();
		if (m.level.getBlockState(pos).canBeReplaced()) {
			m.level.setBlock(pos, m.state, FLAGS);
		} else {
			Block.dropResources(m.state, m.level, pos); // someone built there
		}
	}
}
