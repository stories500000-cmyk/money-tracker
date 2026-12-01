package com.donutprofit;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.render.RenderTickCounter;
import net.minecraft.text.MutableText;
import net.minecraft.text.Style;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;

import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class DonutProfitClient implements ClientModInitializer {

    public static class Transaction {
        public long timestamp;
        public double amount; // positivo = guadagno, negativo = perdita

        public Transaction(long timestamp, double amount) {
            this.timestamp = timestamp;
            this.amount = amount;
        }
    }

    private static final List<Transaction> TRANSACTIONS = new ArrayList<>();
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final File SAVE_FILE = FabricLoader.getInstance().getConfigDir().resolve("donutprofit.json").toFile();

    private static boolean hudVisible = true;

    // Intercetta importi tipo $500, $1.5M, +$250K, -$10,000, $2.4B, $1T
    private static final Pattern MONEY_PATTERN = Pattern.compile("([+-]?)\\$([0-9]{1,3}(?:,[0-9]{3})*(?:\\.[0-9]+)?|[0-9]+(?:\\.[0-9]+)?)([KMBTkmbt]?)");

    // Parole chiave tipiche di guadagno e spesa su DonutSMP
    private static final Pattern GAIN_WORDS = Pattern.compile("(?i)(sold|bought your|received|earned|you won|\\+\\$|sold items|order completed|claimed)");
    private static final Pattern LOSS_WORDS = Pattern.compile("(?i)(you bought|purchased|paid|sent|spent|you lost|-\\$|tax|fee)");

    @Override
    public void onInitializeClient() {
        loadTransactions();

        // 1. Intercetta e colora i messaggi della chat del server
        ClientReceiveMessageEvents.MODIFY_GAME.register((message, overlay) -> {
            if (overlay) return message;

            String plain = message.getString();
            Double delta = parseMoneyDelta(plain);

            if (delta != null && delta != 0.0) {
                addTransaction(delta);

                MutableText updated = message.copy();
                if (delta > 0) {
                    updated.append(Text.literal(" [+" + formatMoney(delta) + "]")
                            .setStyle(Style.EMPTY.withColor(0x55FF55).withBold(true)));
                } else {
                    updated.append(Text.literal(" [" + formatMoney(delta) + "]")
                            .setStyle(Style.EMPTY.withColor(0xFF5555).withBold(true)));
                }
                return updated;
            }
            return message;
        });

        // 2. Renderizza l'HUD a schermo
        HudRenderCallback.EVENT.register(this::renderHud);

        // 3. Comandi client (/profit toggle, /profit reset, /profit test <valore>)
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
            dispatcher.register(ClientCommandManager.literal("profit")
                    .then(ClientCommandManager.literal("toggle").executes(ctx -> {
                        hudVisible = !hudVisible;
                        ctx.getSource().sendFeedback(Text.literal("§6[DonutProfit] §fHUD " + (hudVisible ? "§aAttivato" : "§cDisattivato")));
                        return 1;
                    }))
                    .then(ClientCommandManager.literal("reset").executes(ctx -> {
                        TRANSACTIONS.clear();
                        saveTransactions();
                        ctx.getSource().sendFeedback(Text.literal("§6[DonutProfit] §eStorico azzerato!"));
                        return 1;
                    }))
                    .then(ClientCommandManager.literal("test")
                            .then(ClientCommandManager.argument("amount", DoubleArgumentType.doubleArg())
                                    .executes(ctx -> {
                                        double val = DoubleArgumentType.getDouble(ctx, "amount");
                                        addTransaction(val);
                                        if (val >= 0) {
                                            ctx.getSource().sendFeedback(Text.literal("§7Test transazione: §a+" + formatMoney(val)));
                                        } else {
                                            ctx.getSource().sendFeedback(Text.literal("§7Test transazione: §c" + formatMoney(val)));
                                        }
                                        return 1;
                                    }))));
        });
    }

    private Double parseMoneyDelta(String text) {
        // Ignora messaggi di chat pubblica dei giocatori (es. "<NomeGiocatore> vendo spawner a $5M")
        if (text.matches("^<[^>]+>.*") || text.contains(": $")) {
            return null;
        }

        Matcher matcher = MONEY_PATTERN.matcher(text);
        if (!matcher.find()) return null;

        String sign = matcher.group(1);
        String rawNum = matcher.group(2).replace(",", "");
        String suffix = matcher.group(3).toUpperCase(Locale.ROOT);

        double value;
        try {
            value = Double.parseDouble(rawNum);
        } catch (NumberFormatException e) {
            return null;
        }

        switch (suffix) {
            case "K" -> value *= 1_000.0;
            case "M" -> value *= 1_000_000.0;
            case "B" -> value *= 1_000_000_000.0;
            case "T" -> value *= 1_000_000_000_000.0;
        }

        if ("-".equals(sign)) return -value;
        if ("+".equals(sign)) return value;

        boolean isGain = GAIN_WORDS.matcher(text).find();
        boolean isLoss = LOSS_WORDS.matcher(text).find();

        if (isGain && !isLoss) return value;
        if (isLoss && !isGain) return -value;

        return null;
    }

    private void addTransaction(double amount) {
        long now = System.currentTimeMillis();
        TRANSACTIONS.add(new Transaction(now, amount));
        cleanupOldTransactions(now);
        saveTransactions();
    }

    private void cleanupOldTransactions(long now) {
        long thirtyDaysMs = 30L * 24 * 60 * 60 * 1000;
        Iterator<Transaction> it = TRANSACTIONS.iterator();
        while (it.hasNext()) {
            if (now - it.next().timestamp > thirtyDaysMs) {
                it.remove();
            }
        }
    }

    private double getProfitSince(long durationMs) {
        long cutoff = System.currentTimeMillis() - durationMs;
        double total = 0;
        for (Transaction t : TRANSACTIONS) {
            if (t.timestamp >= cutoff) {
                total += t.amount;
            }
        }
        return total;
    }

    private void renderHud(DrawContext context, RenderTickCounter tickCounter) {
        if (!hudVisible) return;
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.player == null || client.options.hudHidden) return;

        TextRenderer tr = client.textRenderer;

        double hour = getProfitSince(60L * 60 * 1000);
        double day = getProfitSince(24L * 60 * 60 * 1000);
        double week = getProfitSince(7L * 24 * 60 * 60 * 1000);
        double month = getProfitSince(30L * 24 * 60 * 60 * 1000);

        int x = 8;
        int y = 8;
        int width = 148;
        int height = 74;

        // Sfondo scuro semitrasparente + bordo elegante
        context.fill(x, y, x + width, y + height, 0xB8101218);
        // Barra superiore accentata (verde se il bilancio giornaliero è positivo, rossa se negativo)
        int accentColor = day >= 0 ? 0xFF2EE66B : 0xFFFF4757;
        context.fill(x, y, x + width, y + 2, accentColor);

        // Bordi sottili
        context.fill(x, y + height - 1, x + width, y + height, 0x44FFFFFF);
        context.fill(x, y, x + 1, y + height, 0x44FFFFFF);
        context.fill(x + width - 1, y, x + width, y + height, 0x44FFFFFF);

        // Titolo
        context.drawTextWithShadow(tr, Text.literal("DONUT PROFIT").formatted(Formatting.BOLD, Formatting.GOLD), x + 7, y + 6, 0xFFFFFF);

        // Linea divisoria
        context.fill(x + 6, y + 17, x + width - 6, y + 18, 0x33FFFFFF);

        // Righe statistiche
        drawRow(context, tr, "Ora:", hour, x + 7, y + 22, width - 14);
        drawRow(context, tr, "Giorno:", day, x + 7, y + 34, width - 14);
        drawRow(context, tr, "Settimana:", week, x + 7, y + 46, width - 14);
        drawRow(context, tr, "Mese:", month, x + 7, y + 58, width - 14);
    }

    private void drawRow(DrawContext context, TextRenderer tr, String label, double value, int x, int y, int innerWidth) {
        context.drawTextWithShadow(tr, label, x, y, 0xFFB8C0CC);

        String formatted = (value > 0 ? "+" : "") + formatMoney(value);
        int color = value > 0 ? 0xFF55FF55 : (value < 0 ? 0xFFFF5555 : 0xFFAAAAAA);

        int valWidth = tr.getWidth(formatted);
        context.drawTextWithShadow(tr, formatted, x + innerWidth - valWidth, y, color);
    }

    public static String formatMoney(double amount) {
        String sign = amount < 0 ? "-" : "";
        double abs = Math.abs(amount);

        if (abs >= 1_000_000_000_000.0) {
            return String.format(Locale.US, "%s$%.2fT", sign, abs / 1_000_000_000_000.0);
        } else if (abs >= 1_000_000_000.0) {
            return String.format(Locale.US, "%s$%.2fB", sign, abs / 1_000_000_000.0);
        } else if (abs >= 1_000_000.0) {
            return String.format(Locale.US, "%s$%.2fM", sign, abs / 1_000_000.0);
        } else if (abs >= 1_000.0) {
            return String.format(Locale.US, "%s$%.2fK", sign, abs / 1_000.0);
        } else {
            return String.format(Locale.US, "%s$%.0f", sign, abs);
        }
    }

    private void saveTransactions() {
        try (FileWriter writer = new FileWriter(SAVE_FILE)) {
            GSON.toJson(TRANSACTIONS, writer);
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    private void loadTransactions() {
        if (!SAVE_FILE.exists()) return;
        try (FileReader reader = new FileReader(SAVE_FILE)) {
            Type listType = new TypeToken<ArrayList<Transaction>>() {}.getType();
            List<Transaction> loaded = GSON.fromJson(reader, listType);
            if (loaded != null) {
                TRANSACTIONS.clear();
                TRANSACTIONS.addAll(loaded);
                cleanupOldTransactions(System.currentTimeMillis());
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }
}
