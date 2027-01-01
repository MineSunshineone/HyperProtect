package net.coreprotect.paper;

import java.net.URI;

import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.entity.Player;

import net.coreprotect.config.Config;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.ChatComponentParser;
import net.coreprotect.utility.ChatComponentParser.LegacyStyle;
import net.coreprotect.utility.StringUtils;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;

public final class PaperComponentChat {

    private PaperComponentChat() {
    }

    static boolean sendComponent(CommandSender sender, String string, String bypass) {
        if (!(sender instanceof Audience)) {
            return false;
        }

        boolean isConsole = sender instanceof ConsoleCommandSender;
        boolean linkUrls = sender instanceof Player;
        Component built = buildComponent(string, bypass, isConsole, linkUrls);
        ((Audience) sender).sendMessage(built);
        return true;
    }

    static boolean sendInspectorActionBar(Player player, String prefix, String suffix) {
        if (!(player instanceof Audience)) {
            return false;
        }
        Component bar = Component.text(prefix == null ? "" : prefix, NamedTextColor.DARK_AQUA)
                .append(Component.text(suffix == null ? "" : suffix, NamedTextColor.WHITE));
        ((Audience) player).sendActionBar(bar);
        return true;
    }

    public static Component buildComponent(String string, String bypass, boolean isConsole, boolean linkUrls) {
        String resolvedMessage = isConsole ? Chat.downsampleDarkAqua(string) : string;
        String resolvedBypass = isConsole ? Chat.downsampleDarkAqua(bypass) : bypass;
        boolean hoverEvents = !isConsole && (Config.getGlobal() == null || Config.getGlobal().HOVER_EVENTS);

        TextComponent.Builder root = Component.text();
        ChatComponentParser.parseComponentMessage(
                resolvedMessage,
                resolvedBypass,
                linkUrls,
                new AdventureComponentSink(root, isConsole, hoverEvents));

        // Use asComponent() instead of build() for Adventure 4.x (Paper/Leaves/Purpur 1.21.x)
        // and Adventure 5.x (Paper/Folia 26.x) binary compatibility: Adventure 5 changed
        // ComponentBuilder.build() erasure from BuildableComponent to Component, whereas
        // asComponent() keeps descriptor ()Lnet/kyori/adventure/text/Component; in both.
        return root.asComponent();
    }

    private static final class AdventureComponentSink implements ChatComponentParser.ComponentSink {
        private final TextComponent.Builder root;
        private final boolean isConsole;
        private final boolean hoverEvents;

        private AdventureComponentSink(TextComponent.Builder root, boolean isConsole, boolean hoverEvents) {
            this.root = root;
            this.isConsole = isConsole;
            this.hoverEvents = hoverEvents;
        }

        @Override
        public void appendText(String text, LegacyStyle style) {
            root.append(applyStyle(Component.text(text), style));
        }

        @Override
        public void appendUrl(String displayText, String url, LegacyStyle style) {
            root.append(applyStyle(Component.text(displayText), style).clickEvent(ClickEvent.openUrl(url)));
        }

        @Override
        public void appendCommand(String rawCommand, String rawDisplay) {
            appendCommand(rawCommand, rawDisplay, true);
        }

        @Override
        public void appendCommand(String rawCommand, String rawDisplay, boolean showHover) {
            String command = Chat.unescapeComponent(rawCommand);
            String displayText = Chat.unescapeComponent(rawDisplay);
            Component component = buildLegacyComponent(displayText, null, true);
            if (!isConsole) {
                component = component.clickEvent(ClickEvent.runCommand(command));
                if (hoverEvents && showHover) {
                    component = component.hoverEvent(HoverEvent.showText(buildLegacyComponent(StringUtils.hoverCommandFilter(command), null, false)));
                }
            }
            root.append(component);
        }

        @Override
        public void appendPopup(String rawHover, String rawDisplay) {
            String hoverText = Chat.unescapeComponent(rawHover);
            String displayText = Chat.unescapeComponent(rawDisplay);
            Component component = buildLegacyComponent(displayText, null, true);
            if (hoverEvents && !hoverText.isEmpty()) {
                component = component.hoverEvent(HoverEvent.showText(buildLegacyComponent(hoverText, null, false)));
            }
            root.append(component);
        }

        @Override
        public void appendTranslate(String rawKey, String rawFallback, String rawHover, String rawSuggestCmd, String rawConsoleFallback, LegacyStyle inheritedStyle) {
            String key = Chat.unescapeComponent(rawKey);
            String fallback = Chat.unescapeComponent(rawFallback);
            String hoverText = Chat.unescapeComponent(rawHover);
            String suggestCmd = Chat.unescapeComponent(rawSuggestCmd);
            String consoleFallback = Chat.unescapeComponent(rawConsoleFallback);

            if (isConsole) {
                String consoleText = !consoleFallback.isEmpty() ? consoleFallback : fallback;
                root.append(buildLegacyComponent(consoleText, inheritedStyle, true));
                return;
            }

            ChatComponentParser.StyledText styledFallback = ChatComponentParser.extractLeadingStyle(fallback, inheritedStyle, true);
            Component component = applyStyle(Component.translatable(key, styledFallback.text()), styledFallback.style());
            if (hoverEvents && !hoverText.isEmpty()) {
                component = component.hoverEvent(HoverEvent.showText(buildLegacyComponent(hoverText, null, false)));
            }
            if (!suggestCmd.isEmpty()) {
                component = component.clickEvent(ClickEvent.suggestCommand(suggestCmd));
            }
            root.append(component);
        }

        @Override
        public void appendSuggest(String rawCommand, String rawHover, String rawDisplay, String rawConsoleDisplay, LegacyStyle inheritedStyle) {
            String command = Chat.unescapeComponent(rawCommand);
            String hoverText = Chat.unescapeComponent(rawHover);
            String displayText = Chat.unescapeComponent(rawDisplay);
            String consoleDisplay = Chat.unescapeComponent(rawConsoleDisplay);

            if (isConsole) {
                String consoleText = !consoleDisplay.isEmpty() ? consoleDisplay : displayText;
                root.append(buildLegacyComponent(consoleText, inheritedStyle, true));
                return;
            }

            Component component = buildLegacyComponent(displayText, inheritedStyle, true);
            if (!command.isEmpty()) {
                component = component.clickEvent(ClickEvent.suggestCommand(command));
            }
            if (hoverEvents && !hoverText.isEmpty()) {
                component = component.hoverEvent(HoverEvent.showText(buildLegacyComponent(hoverText, null, false)));
            }
            root.append(component);
        }

        @Override
        public void appendBypass(String bypassText) {
            root.append(Component.text(bypassText));
        }

        @Override
        public void appendBypass(String text, boolean strike) {
            // Sign text stays literal; never interpret its embedded tags or links.
            root.append(Component.text(text).decoration(TextDecoration.STRIKETHROUGH, strike));
        }
    }

    static boolean sendMessage(CommandSender sender, String message) {
        if (!(sender instanceof Audience) || sender instanceof ConsoleCommandSender || !(sender instanceof Player)) {
            return false;
        }

        TextComponent.Builder root = Component.text();
        ChatComponentParser.appendLegacyText(message, true, null, true, new ChatComponentParser.SegmentSink() {
            @Override
            public void appendText(String text, LegacyStyle style) {
                root.append(applyStyle(Component.text(text), style));
            }

            @Override
            public void appendUrl(String displayText, String url, LegacyStyle style) {
                root.append(applyStyle(Component.text(displayText), style).clickEvent(ClickEvent.openUrl(url)));
            }
        });

        ((Audience) sender).sendMessage(root.asComponent());
        return true;
    }

    static boolean sendLink(CommandSender sender, String label, String display, String suffix, String url) {
        URI uri = ChatComponentParser.parseHttpUri(url);
        if (!(sender instanceof Audience) || sender instanceof ConsoleCommandSender || !(sender instanceof Player) || uri == null) {
            return false;
        }

        String safeLabel = label == null ? "" : label;
        String safeDisplay = display == null ? "" : display;
        String safeSuffix = suffix == null ? "" : suffix;
        TextComponent.Builder root = Component.text();
        LegacyStyle style = ChatComponentParser.appendLegacyText(safeLabel, false, null, true, new ChatComponentParser.SegmentSink() {
            @Override
            public void appendText(String text, LegacyStyle partStyle) {
                root.append(applyStyle(Component.text(text), partStyle));
            }

            @Override
            public void appendUrl(String displayText, String linkUrl, LegacyStyle partStyle) {
                root.append(applyStyle(Component.text(displayText), partStyle));
            }
        });

        if (!safeDisplay.isEmpty()) {
            ClickEvent clickEvent = ClickEvent.openUrl(uri.toString());
            style = ChatComponentParser.appendLegacyText(safeDisplay, false, style, true, new ChatComponentParser.SegmentSink() {
                @Override
                public void appendText(String text, LegacyStyle partStyle) {
                    root.append(applyStyle(Component.text(text), partStyle).clickEvent(clickEvent));
                }

                @Override
                public void appendUrl(String displayText, String linkUrl, LegacyStyle partStyle) {
                    root.append(applyStyle(Component.text(displayText), partStyle).clickEvent(clickEvent));
                }
            });
        }

        if (!safeSuffix.isEmpty()) {
            ChatComponentParser.appendLegacyText(safeSuffix, false, style, true, new ChatComponentParser.SegmentSink() {
                @Override
                public void appendText(String text, LegacyStyle partStyle) {
                    root.append(applyStyle(Component.text(text), partStyle));
                }

                @Override
                public void appendUrl(String displayText, String linkUrl, LegacyStyle partStyle) {
                    root.append(applyStyle(Component.text(displayText), partStyle));
                }
            });
        }

        ((Audience) sender).sendMessage(root.asComponent());
        return true;
    }

    private static Component buildLegacyComponent(String text, LegacyStyle initialStyle, boolean allowObfuscated) {
        TextComponent.Builder builder = Component.text();
        ChatComponentParser.appendLegacyText(text, false, initialStyle, allowObfuscated, new ChatComponentParser.SegmentSink() {
            @Override
            public void appendText(String segment, LegacyStyle style) {
                builder.append(applyStyle(Component.text(segment), style));
            }

            @Override
            public void appendUrl(String displayText, String url, LegacyStyle style) {
                builder.append(applyStyle(Component.text(displayText), style));
            }
        });
        Component built = builder.asComponent();
        if (built instanceof TextComponent textComponent && textComponent.content().isEmpty() && textComponent.children().size() == 1) {
            return textComponent.children().get(0);
        }
        return built;
    }

    private static Component applyStyle(Component component, LegacyStyle style) {
        if (style == null || style == LegacyStyle.EMPTY) {
            return component;
        }
        Component styled = component;
        if (style.hexColor() != null) {
            styled = styled.color(TextColor.color(Integer.parseInt(style.hexColor(), 16)));
        }
        else if (style.legacyColorChar() != '\0') {
            NamedTextColor namedColor = namedColor(style.legacyColorChar());
            if (namedColor != null) {
                styled = styled.color(namedColor);
            }
        }
        if (style.bold()) {
            styled = styled.decoration(TextDecoration.BOLD, true);
        }
        if (style.italic()) {
            styled = styled.decoration(TextDecoration.ITALIC, true);
        }
        if (style.underlined()) {
            styled = styled.decoration(TextDecoration.UNDERLINED, true);
        }
        if (style.strikethrough()) {
            styled = styled.decoration(TextDecoration.STRIKETHROUGH, true);
        }
        if (style.obfuscated()) {
            styled = styled.decoration(TextDecoration.OBFUSCATED, true);
        }
        return styled;
    }

    private static NamedTextColor namedColor(char code) {
        switch (code) {
            case '0':
                return NamedTextColor.BLACK;
            case '1':
                return NamedTextColor.DARK_BLUE;
            case '2':
                return NamedTextColor.DARK_GREEN;
            case '3':
                return NamedTextColor.DARK_AQUA;
            case '4':
                return NamedTextColor.DARK_RED;
            case '5':
                return NamedTextColor.DARK_PURPLE;
            case '6':
                return NamedTextColor.GOLD;
            case '7':
                return NamedTextColor.GRAY;
            case '8':
                return NamedTextColor.DARK_GRAY;
            case '9':
                return NamedTextColor.BLUE;
            case 'a':
                return NamedTextColor.GREEN;
            case 'b':
                return NamedTextColor.AQUA;
            case 'c':
                return NamedTextColor.RED;
            case 'd':
                return NamedTextColor.LIGHT_PURPLE;
            case 'e':
                return NamedTextColor.YELLOW;
            case 'f':
                return NamedTextColor.WHITE;
            default:
                return null;
        }
    }
}
