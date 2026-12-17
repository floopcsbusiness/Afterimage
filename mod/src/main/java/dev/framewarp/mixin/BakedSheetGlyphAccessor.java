package dev.framewarp.mixin;

import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.minecraft.client.gui.font.glyphs.BakedSheetGlyph;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Where a glyph sits in its font texture and on screen, for ItemCursor to copy it. */
@Mixin(BakedSheetGlyph.class)
public interface BakedSheetGlyphAccessor {
	@Accessor("textureView") GpuTextureView framewarp$textureView();
	@Accessor("u0") float framewarp$u0();
	@Accessor("u1") float framewarp$u1();
	@Accessor("v0") float framewarp$v0();
	@Accessor("v1") float framewarp$v1();
	@Accessor("left") float framewarp$left();
	@Accessor("right") float framewarp$right();
	@Accessor("up") float framewarp$up();
	@Accessor("down") float framewarp$down();
}
