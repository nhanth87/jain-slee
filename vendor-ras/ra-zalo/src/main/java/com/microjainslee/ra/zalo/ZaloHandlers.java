/*
 * micro-jainslee 1.2.2
 *
 * Dual-licensed: GPLv3 (Section A) OR Commercial License (Section B).
 * See the LICENSE file at the root of this repository for the full text.
 *
 * Copyright (c) 2026 Tran Nhan (nhanth87). All rights reserved.
 * Contact: nhanth87@gmail.com
 */

package com.microjainslee.ra.zalo;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Update routing in the style of the community SDKs ({@code bot.onText(regex, …)},
 * {@code CommandHandler("start", …)}, {@code bot.on("message.image.received", …)}), for an SBB's
 * {@code onEvent(ZaloUpdateEvent)} or an RA listener. Immutable once built; first match wins:
 *
 * <ol>
 *   <li>command — text {@code /name args…} (case-insensitive name);</li>
 *   <li>text pattern — {@link Matcher#find()} on the text, in registration order;</li>
 *   <li>event name — exact {@code event_name};</li>
 *   <li>fallback.</li>
 * </ol>
 */
public final class ZaloHandlers {

    /** {@code /name} handler: the update and the argument string after the command. */
    @FunctionalInterface
    public interface CommandHandler {
        void handle(ZaloUpdate update, String args);
    }

    private record TextRoute(Pattern pattern, BiConsumer<ZaloUpdate, Matcher> handler) {
    }

    private static final Pattern COMMAND = Pattern.compile("^/([\\p{L}\\p{N}_]+)(?:\\s+(.*))?$", Pattern.DOTALL);

    private final Map<String, CommandHandler> commands;
    private final List<TextRoute> texts;
    private final Map<String, Consumer<ZaloUpdate>> events;
    private final Consumer<ZaloUpdate> fallback;

    private ZaloHandlers(Builder b) {
        this.commands = Map.copyOf(b.commands);
        this.texts = List.copyOf(b.texts);
        this.events = Map.copyOf(b.events);
        this.fallback = b.fallback;
    }

    public static Builder builder() {
        return new Builder();
    }

    /** Routes one update; false when nothing (not even a fallback) handled it. */
    public boolean dispatch(ZaloUpdate update) {
        if (update == null || update.message() == null) {
            return false;
        }
        String text = update.message().text() == null ? "" : update.message().text().strip();
        if (update.isText()) {
            Matcher c = COMMAND.matcher(text);
            if (c.matches()) {
                CommandHandler h = commands.get(c.group(1).toLowerCase(Locale.ROOT));
                if (h != null) {
                    h.handle(update, c.group(2) == null ? "" : c.group(2).strip());
                    return true;
                }
            }
            for (TextRoute r : texts) {
                Matcher m = r.pattern().matcher(text);
                if (m.find()) {
                    r.handler().accept(update, m);
                    return true;
                }
            }
        }
        Consumer<ZaloUpdate> e = events.get(update.eventName());
        if (e != null) {
            e.accept(update);
            return true;
        }
        if (fallback != null) {
            fallback.accept(update);
            return true;
        }
        return false;
    }

    public static final class Builder {
        private final Map<String, CommandHandler> commands = new LinkedHashMap<>();
        private final List<TextRoute> texts = new ArrayList<>();
        private final Map<String, Consumer<ZaloUpdate>> events = new LinkedHashMap<>();
        private Consumer<ZaloUpdate> fallback;

        /** {@code /name …}; {@code name} without the slash. */
        public Builder onCommand(String name, CommandHandler handler) {
            commands.put(name.replaceFirst("^/", "").toLowerCase(Locale.ROOT), handler);
            return this;
        }

        public Builder onText(Pattern pattern, BiConsumer<ZaloUpdate, Matcher> handler) {
            texts.add(new TextRoute(pattern, handler));
            return this;
        }

        public Builder onText(String regex, BiConsumer<ZaloUpdate, Matcher> handler) {
            return onText(Pattern.compile(regex, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE), handler);
        }

        /** Exact {@code event_name}, e.g. {@link ZaloUpdate#IMAGE}. */
        public Builder on(String eventName, Consumer<ZaloUpdate> handler) {
            events.put(eventName, handler);
            return this;
        }

        public Builder otherwise(Consumer<ZaloUpdate> handler) {
            this.fallback = handler;
            return this;
        }

        public ZaloHandlers build() {
            return new ZaloHandlers(this);
        }
    }
}
