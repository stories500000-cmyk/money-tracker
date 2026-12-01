package com.donutprofit;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;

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
        public double amount;

        public Transaction(long timestamp, double amount) {
            this.timestamp = timestamp;
            this.amount = amount;
        }
    }

    private static final List<Transaction> TRANSACTIONS = new ArrayList<>();
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final File SAVE_FILE = FabricLoader.getInstance().getConfigDir().resolve("donutprofit.json").toFile();

    private static final Pattern MONEY_PATTERN = Pattern.compile("([+-]?)\\$([0-9]{1,3}(?:,[0-9]{3})*(?:\\.[0-9]+)?|[0-9]+(?:\\.[0-9]+)?)([KMBTkmbt]?)");
    private static final Pattern GAIN_WORDS = Pattern.compile("(?i)(sold|bought your|received|earned|you won|\\+\\$|sold items|order completed|claimed)");
    private static final Pattern LOSS_WORDS = Pattern.compile("(?i)(you bought|purchased|paid|sent|spent|you lost|-\\$|tax|fee)");

    @Override
    public void onInitializeClient() {
        loadTransactions();

        ClientReceiveMessageEvents.MODIFY_GAME.register((message, overlay) -> {
            if (overlay) return message;

            String plain = message.getString();
            Double delta = parseMoneyDelta(plain);

            if (delta != null && delta != 0.0) {
                addTransaction(delta);

                MutableComponent updated = message.copy();
                if (delta > 0) {
                    updated.append(Component.literal(" [+" + formatMoney(delta) + "]")
                            .withStyle(Style.EMPTY.withColor(0x55FF55).withBold(true)));
                } else {
                    updated.append(Component.literal(" [" + formatMoney(delta) + "]")
                            .withStyle(Style.EMPTY.withColor(0xFF5555).withBold(true)));
                }
                return updated;
            }
            return message;
        });
    }

    private Double parseMoneyDelta(String text) {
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

    public static double getProfitSince(long durationMs) {
        long cutoff = System.currentTimeMillis() - durationMs;
        double total = 0;
        for (Transaction t : TRANSACTIONS) {
            if (t.timestamp >= cutoff) {
                total += t.amount;
            }
        }
        return total;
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
