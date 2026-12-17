package dev.framewarp;

import com.mojang.renderpearl.backend.opengl.GlTexture;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTexture;
import dev.framewarp.mixin.BakedSheetGlyphAccessor;
import dev.framewarp.mixin.FontAccessor;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.font.glyphs.BakedGlyph;
import net.minecraft.client.gui.font.glyphs.BakedSheetGlyph;
import net.minecraft.network.chat.Style;
import net.minecraft.util.ARGB;
import net.minecraft.util.StringDecomposer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.render.GuiItemAtlas;
import net.minecraft.world.item.ItemStack;
import org.lwjgl.sdl.SDLMouse;
import org.lwjgl.sdl.SDLSurface;
import org.lwjgl.sdl.SDL_Surface;
import org.lwjgl.system.MemoryUtil;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.nio.ByteBuffer;
import java.util.Objects;

import static org.lwjgl.opengl.GL45C.*;

/**
 * The item carried in an inventory becomes the OS mouse cursor, which moves at the mouse's rate whatever the frame rate.
 * The icon is read once from Minecraft's GUI item atlas the first frame the item is drawn; after that the game skips it.
 */
public final class ItemCursor {
	// Asked for this frame by the screen and not yet a cursor: where the game draws it, to find it among the atlas blits.
	private static ItemStack wanted;
	private static String wantedCount;
	private static int wantX, wantY, wantYOffset;
	private static GuiItemAtlas.SlotView slot;
	private static boolean seen;
	// What the cursor shows now.
	private static long cursor;
	private static ItemStack shown;
	private static String shownCount;
	private static int shownYOffset;

	private ItemCursor() {}

	/** From AbstractContainerScreen.extractFloatingItem. True: the cursor already shows it, so the game must not draw it. */
	public static boolean onFloatingItem(ItemStack stack, int x, int y, int yOffset, String count) {
		if (!Config.itemCursor) return false;
		seen = true;
		if (cursor != 0 && ItemStack.isSameItemSameComponents(stack, shown) && stack.getCount() == shown.getCount()
				&& Objects.equals(count, shownCount) && yOffset == shownYOffset) return true;
		wanted = stack.copy();
		wantedCount = count;
		wantX = x;
		wantY = y;
		wantYOffset = yOffset;
		slot = null;
		return false;
	}

	/** From GuiRenderer.submitBlitFromItemAtlas. */
	public static void onAtlasBlit(int x, int y, GuiItemAtlas.SlotView view) {
		if (wanted != null && x == wantX && y == wantY) slot = view;
	}

	/** After the GUI was drawn: the atlas holds this frame's icons. */
	public static void afterGui() {
		if (!seen) {
			if (cursor != 0) {
				SDLMouse.SDL_SetCursor(SDLMouse.SDL_GetDefaultCursor());
				SDLMouse.SDL_DestroyCursor(cursor);
				cursor = 0;
				shown = null;
			}
			wanted = null;
			return;
		}
		seen = false;
		if (wanted != null && slot != null) {
			long c = build(wanted, wantedCount, wantYOffset, slot);
			if (c != 0) {
				SDLMouse.SDL_SetCursor(c);
				if (cursor != 0) SDLMouse.SDL_DestroyCursor(cursor);
				cursor = c;
				shown = wanted;
				shownCount = wantedCount;
				shownYOffset = wantYOffset;
			}
		}
		wanted = null;
		slot = null;
		if (cursor != 0) SDLMouse.SDL_SetCursor(cursor);  // every frame: Minecraft's own cursor changes replace it
	}

	/** The stack count in Minecraft's own font (resource packs included), where GuiGraphicsExtractor.itemDecorations puts it. */
	private static void drawText(BufferedImage img, String text, int s) {
		Font font = Minecraft.getInstance().font;
		for (boolean shadow : new boolean[] {true, false}) {
			float[] pen = {17 - font.width(text)};
			StringDecomposer.iterateFormatted(text, Style.EMPTY, (pos, style, cp) -> {
				BakedGlyph glyph = ((FontAccessor) font).framewarp$getGlyph(cp, style);
				int rgb = style.getColor() != null ? style.getColor().getValue() : 0xFFFFFF;
				float off = shadow ? glyph.info().getShadowOffset() : 0;
				if (glyph instanceof BakedSheetGlyph)
					blitGlyph(img, (BakedSheetGlyphAccessor) glyph, pen[0] + off, 9 + off, shadow ? ARGB.scaleRGB(rgb, 0.25F) : rgb, s);
				pen[0] += glyph.info().getAdvance(style.isBold());
				return true;
			});
		}
	}

	private static void blitGlyph(BufferedImage img, BakedSheetGlyphAccessor g, float x, float y, int rgb, int s) {
		GpuTexture tex = g.framewarp$textureView().texture();
		int tw = tex.getWidth(0), th = tex.getHeight(0);
		float u0 = g.framewarp$u0(), u1 = g.framewarp$u1(), v0 = g.framewarp$v0(), v1 = g.framewarp$v1();
		int tx0 = (int) Math.floor(Math.min(u0, u1) * tw), ty0 = (int) Math.floor(Math.min(v0, v1) * th);
		int w = (int) Math.ceil(Math.max(u0, u1) * tw) - tx0, h = (int) Math.ceil(Math.max(v0, v1) * th) - ty0;
		if (w <= 0 || h <= 0) return;
		boolean red = tex.getFormat() == GpuFormat.R8_UNORM;  // plain fonts: coverage only, drawn white
		int bpp = red ? 1 : 4;
		ByteBuffer px = MemoryUtil.memAlloc(w * h * bpp);
		try {
			read(((GlTexture) tex).glId(), tx0, ty0, w, h, red ? GL_RED : GL_RGBA, px);
			float left = (x + g.framewarp$left()) * s, right = (x + g.framewarp$right()) * s;
			float top = (y + g.framewarp$up()) * s, bottom = (y + g.framewarp$down()) * s;
			for (int py = Math.max(0, Math.round(top)); py < Math.min(img.getHeight(), Math.round(bottom)); py++) {
				for (int qx = Math.max(0, Math.round(left)); qx < Math.min(img.getWidth(), Math.round(right)); qx++) {
					float fu = u0 + (qx + 0.5F - left) / (right - left) * (u1 - u0), fv = v0 + (py + 0.5F - top) / (bottom - top) * (v1 - v0);
					int c = Math.clamp((int) (fu * tw) - tx0, 0, w - 1), r = Math.clamp((int) (fv * th) - ty0, 0, h - 1), i = (r * w + c) * bpp;
					int a = px.get(i + (red ? 0 : 3)) & 0xFF;
					if (a == 0) continue;
					int tr = red ? 255 : px.get(i) & 0xFF, tg = red ? 255 : px.get(i + 1) & 0xFF, tb = red ? 255 : px.get(i + 2) & 0xFF;
					int sr = tr * (rgb >> 16 & 0xFF) / 255, sg = tg * (rgb >> 8 & 0xFF) / 255, sb = tb * (rgb & 0xFF) / 255;
					int d = img.getRGB(qx, py), da = d >>> 24, oa = a + da * (255 - a) / 255;  // source over
					int or = (sr * a + (d >> 16 & 0xFF) * da * (255 - a) / 255) / oa, og = (sg * a + (d >> 8 & 0xFF) * da * (255 - a) / 255) / oa,
							ob = (sb * a + (d & 0xFF) * da * (255 - a) / 255) / oa;
					img.setRGB(qx, py, oa << 24 | or << 16 | og << 8 | ob);
				}
			}
		} finally {
			MemoryUtil.memFree(px);
		}
	}

	/** Texture to CPU memory with default pack state; other mods (Voxy) leave a pack buffer bound or rows set. */
	private static void read(int tex, int x, int y, int w, int h, int format, ByteBuffer out) {
		int buffer = glGetInteger(GL_PIXEL_PACK_BUFFER_BINDING), align = glGetInteger(GL_PACK_ALIGNMENT),
				rowLength = glGetInteger(GL_PACK_ROW_LENGTH), skipRows = glGetInteger(GL_PACK_SKIP_ROWS), skipPixels = glGetInteger(GL_PACK_SKIP_PIXELS);
		glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
		glPixelStorei(GL_PACK_ALIGNMENT, 1);
		glPixelStorei(GL_PACK_ROW_LENGTH, 0);
		glPixelStorei(GL_PACK_SKIP_ROWS, 0);
		glPixelStorei(GL_PACK_SKIP_PIXELS, 0);
		glGetTextureSubImage(tex, 0, x, y, 0, w, h, 1, format, GL_UNSIGNED_BYTE, out);
		glBindBuffer(GL_PIXEL_PACK_BUFFER, buffer);
		glPixelStorei(GL_PACK_ALIGNMENT, align);
		glPixelStorei(GL_PACK_ROW_LENGTH, rowLength);
		glPixelStorei(GL_PACK_SKIP_ROWS, skipRows);
		glPixelStorei(GL_PACK_SKIP_PIXELS, skipPixels);
	}

	private static long build(ItemStack stack, String count, int yOffset, GuiItemAtlas.SlotView view) {
		GpuTexture tex = view.textureView().texture();
		int tw = tex.getWidth(0), th = tex.getHeight(0);
		int x0 = Math.round(Math.min(view.u0(), view.u1()) * tw), y0 = Math.round(Math.min(view.v0(), view.v1()) * th);
		int n = Math.round(Math.abs(view.u1() - view.u0()) * tw);  // 16 * GUI scale
		int s = Math.max(1, n / 16), size = 20 * s;                 // room for the count below and right of the icon
		ByteBuffer px = MemoryUtil.memAlloc(n * n * 4);
		BufferedImage img = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
		try {
			read(((GlTexture) tex).glId(), x0, y0, n, n, GL_RGBA, px);
			for (int r = 0; r < n; r++) {
				for (int c = 0; c < n; c++) {
					int i = ((n - 1 - r) * n + c) * 4;  // GL rows run bottom-up
					int a = px.get(i + 3) & 0xFF;
					if (a == 0) continue;
					int red = Math.min(255, (px.get(i) & 0xFF) * 255 / a), green = Math.min(255, (px.get(i + 1) & 0xFF) * 255 / a),
							blue = Math.min(255, (px.get(i + 2) & 0xFF) * 255 / a);  // the atlas is premultiplied
					img.setRGB(c, r, a << 24 | red << 16 | green << 8 | blue);
				}
			}
		} finally {
			MemoryUtil.memFree(px);
		}
		Graphics2D g = img.createGraphics();
		if (stack.isBarVisible()) {  // durability bar, as GuiGraphicsExtractor.itemBar draws it
			g.setColor(Color.BLACK);
			g.fillRect(2 * s, 13 * s, 13 * s, 2 * s);
			g.setColor(new Color(stack.getBarColor()));
			g.fillRect(2 * s, 13 * s, stack.getBarWidth() * s, s);
		}
		String text = count != null ? count : stack.getCount() > 1 ? Integer.toString(stack.getCount()) : null;
		if (text != null) drawText(img, text, s);
		g.dispose();
		ByteBuffer rgba = MemoryUtil.memAlloc(size * size * 4);
		try {
			for (int i = 0; i < size * size; i++) {
				int argb = img.getRGB(i % size, i / size);
				rgba.put((byte) (argb >> 16)).put((byte) (argb >> 8)).put((byte) argb).put((byte) (argb >>> 24));
			}
			rgba.flip();
			// RGBA bytes, the format Minecraft's own window icon uses; SDL copies the pixels into the cursor.
			SDL_Surface surface = SDLSurface.SDL_CreateSurfaceFrom(size, size, 376840196, rgba, size * 4);
			if (surface == null) return 0;
			long c = SDLMouse.SDL_CreateColorCursor(surface, 8 * s, yOffset * s);  // the game puts the mouse 8 px right of and yOffset below the corner
			SDLSurface.SDL_DestroySurface(surface);
			return c;
		} finally {
			MemoryUtil.memFree(rgba);
		}
	}
}
