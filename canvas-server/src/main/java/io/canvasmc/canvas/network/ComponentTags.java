package io.canvasmc.canvas.network;

import io.papermc.paper.adventure.AdventureComponent;
import java.util.HexFormat;
import java.util.List;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentContents;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.contents.PlainTextContents;
import org.jspecify.annotations.Nullable;

/**
 * Translates components that consist only of text, colors, decorations and fonts to tags without the codecs. These are most of the components that
 * are sent all the time: scoreboards, player list, boss bars, holograms.
 * <p>
 * The tags are equal to those of the codec, and their entries were added in the same order. Everything else is left to the codec.
 */
public final class ComponentTags {

    private static final boolean DISABLED = Boolean.getBoolean("canvas.disableComponentTags");
    private static final Class<?> ADVENTURE_TEXT = net.kyori.adventure.text.Component.text("text").getClass();
    private static final Class<?> ADVENTURE_COLOR = TextColor.color(1).getClass();
    private static final HexFormat UPPER_CASE = HexFormat.of().withUpperCase();

    private ComponentTags() {
    }

    /**
     * @return a new tag, or null if the codec has to be used
     */
    public static @Nullable Tag create(final Component component) {
        if (DISABLED) {
            return null;
        }
        if (component instanceof final MutableComponent mutable) {
            return createVanilla(mutable);
        }
        // translations for the locale of the player do not change components without translatable parts and hover events
        return component instanceof final AdventureComponent adventure ? createAdventure(adventure.adventure$component()) : null;
    }

    private static @Nullable Tag createVanilla(final MutableComponent component) {
        final ComponentContents contents = component.getContents();
        if (!(contents instanceof PlainTextContents.LiteralContents) && contents != PlainTextContents.EMPTY) {
            return null;
        }
        final String text = ((PlainTextContents)contents).text();
        if (text == null) {
            return null;
        }
        final List<Component> siblings = component.getSiblings();
        if (siblings.isEmpty() && component.getStyle().isEmpty()) {
            return StringTag.valueOf(text);
        }

        final CompoundTag ret = new CompoundTag();
        ret.putString("text", text);
        if (!siblings.isEmpty()) {
            final ListTag extra = new ListTag();
            for (int i = 0, len = siblings.size(); i < len; ++i) {
                final Tag tag = create(siblings.get(i));
                if (tag == null) {
                    return null;
                }
                extra.add(tag);
            }
            ret.put("extra", extra);
        }
        return component.getStyle().canvas$addTo(ret) ? ret : null;
    }

    private static @Nullable Tag createAdventure(final net.kyori.adventure.text.Component component) {
        if (component.getClass() != ADVENTURE_TEXT) {
            return null;
        }
        final String text = ((TextComponent)component).content();
        final List<net.kyori.adventure.text.Component> children = component.children();
        final net.kyori.adventure.text.format.Style style = component.style();
        final boolean plain = style.isEmpty();
        if (plain && children.isEmpty()) {
            return StringTag.valueOf(text);
        }
        if (!plain && (style.clickEvent() != null || style.hoverEvent() != null)) {
            return null;
        }

        final CompoundTag ret = new CompoundTag();
        ret.putString("text", text);
        if (!children.isEmpty()) {
            final ListTag extra = new ListTag();
            for (int i = 0, len = children.size(); i < len; ++i) {
                final Tag tag = createAdventure(children.get(i));
                if (tag == null) {
                    return null;
                }
                extra.add(tag);
            }
            ret.put("extra", extra);
        }
        if (plain) {
            return ret;
        }

        final TextColor color = style.color();
        if (color != null) {
            ret.putString("color", color instanceof final NamedTextColor named ? NamedTextColor.NAMES.keyOrThrow(named)
                : color.getClass() == ADVENTURE_COLOR ? formatColor(color.value()) : color.asHexString());
        }
        if (style.shadowColor() != null) {
            ret.putInt("shadow_color", style.shadowColor().value());
        }
        addDecoration(ret, "bold", style.decoration(TextDecoration.BOLD));
        addDecoration(ret, "italic", style.decoration(TextDecoration.ITALIC));
        addDecoration(ret, "underlined", style.decoration(TextDecoration.UNDERLINED));
        addDecoration(ret, "strikethrough", style.decoration(TextDecoration.STRIKETHROUGH));
        addDecoration(ret, "obfuscated", style.decoration(TextDecoration.OBFUSCATED));
        if (style.insertion() != null) {
            ret.putString("insertion", style.insertion());
        }
        final Key font = style.font();
        if (font != null) {
            ret.putString("font", font.asString());
        }
        return ret;
    }

    private static void addDecoration(final CompoundTag tag, final String name, final TextDecoration.State state) {
        if (state != TextDecoration.State.NOT_SET) {
            tag.putBoolean(name, state == TextDecoration.State.TRUE);
        }
    }

    /**
     * Same as formatting with {@code #%06X}
     *
     * @param rgb from 0 to 0xFFFFFF
     */
    public static String formatColor(final int rgb) {
        return "#" + UPPER_CASE.toHexDigits(rgb, 6);
    }
}
