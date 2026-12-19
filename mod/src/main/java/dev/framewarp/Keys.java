package dev.framewarp;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.KeyMapping;
import net.minecraft.resources.Identifier;

/** Rebindable in Options → Controls → Key Binds; OptionsMixin adds them to Minecraft's list. */
public final class Keys {
	private static final KeyMapping.Category CATEGORY = KeyMapping.Category.register(Identifier.fromNamespaceAndPath("framewarp", "main"));
	public static final KeyMapping FRAME_GEN = new KeyMapping("key.framewarp.frame_gen", InputConstants.KEY_F7, CATEGORY);
	public static final KeyMapping WARP = new KeyMapping("key.framewarp.warp", InputConstants.KEY_F8, CATEGORY);
	public static final KeyMapping OVERLAY = new KeyMapping("key.framewarp.overlay", InputConstants.KEY_F9, CATEGORY);

	private Keys() {}
}
