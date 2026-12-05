package limitforge.core;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Recorded order-by-order market data played into one instrument as background flow: a LOBSTER
 * message file (lobsterdata.com, built from Nasdaq TotalView-ITCH), applied on the virtual clock
 * so a test meets a realistic market that is the same on every run.
 *
 * <p>Submissions (type 1) enter limit orders for the {@code maker}; cancellations (2) and deletions
 * (3) amend or cancel them. An execution of a visible order (4) is, with {@link Executions#TRADE},
 * an immediate-or-cancel order from the {@code taker} on the other side at the execution price,
 * so whatever rests ahead of the recorded order (a test's own order, say) trades first; with
 * {@link Executions#REMOVE} it only takes the quantity off the recorded order (ABIDES' market
 * replay). Executions of hidden orders (5) and cross trades (6) leave the book alone and are
 * skipped. A trading halt (7, price -1) halts the instrument and its resumption (price 1) re-opens
 * it. Events for orders the replay never entered (resting before the file starts) or that are gone
 * (a test's order took them) are skipped and counted.
 *
 * @param maker    the participant whose orders are the recorded ones
 * @param taker    the participant that replays executions with {@link Executions#TRADE}
 * @param day      the trading day the file is played on
 * @param source   where the messages came from (a file), or null if given inline
 * @param offset   added to each message's time (already applied to {@code messages})
 * @param messages in time order, times already shifted by {@code offset}
 */
public record Replay(String symbol, String maker, String taker, int day, Executions executions, String source,
                     Duration offset, List<Message> messages) {

    /** How executions of visible orders (type 4) are replayed. */
    public enum Executions {
        /** As an immediate-or-cancel order against the book (orders ahead of the recorded one trade first). */
        TRADE,
        /** By taking the quantity off the recorded order, with no trade. */
        REMOVE
    }

    /**
     * One LOBSTER message.
     *
     * @param type    1 submission, 2 cancellation, 3 deletion, 4 visible execution, 5 hidden execution,
     *                6 cross trade, 7 trading halt
     * @param price   in currency units (LOBSTER's dollars × 10000, divided back); for type 7 -1, 0 or 1
     * @param side    the side of the order (for executions, of the resting order)
     */
    public record Message(LocalTime time, int type, long orderId, long size, BigDecimal price, Side side) {
        public Message {
            Objects.requireNonNull(time, "time");
            if (type < 1 || type > 7) throw new IllegalArgumentException("event type must be 1–7, not " + type);
            if (size < 0) throw new IllegalArgumentException("size cannot be negative");
        }
    }

    public Replay {
        Objects.requireNonNull(symbol, "symbol");
        maker = maker == null ? "REPLAY-MM-" + symbol : maker;
        taker = taker == null ? "REPLAY-TK-" + symbol : taker;
        if (maker.equals(taker)) throw new IllegalArgumentException("replay " + symbol + ": maker and taker must differ");
        if (day < 1) throw new IllegalArgumentException("replay " + symbol + ": day must be 1 or later");
        executions = executions == null ? Executions.TRADE : executions;
        offset = offset == null ? Duration.ZERO : offset;
        // Scenario files (and so journals) give durations in milliseconds.
        if (offset.toNanos() % 1_000_000 != 0) throw new IllegalArgumentException("replay " + symbol + ": offset must be whole milliseconds");
        messages = List.copyOf(messages);
        if (messages.isEmpty()) throw new IllegalArgumentException("replay " + symbol + ": no messages");
        for (int i = 1; i < messages.size(); i++) {
            if (messages.get(i).time().isBefore(messages.get(i - 1).time())) {
                throw new IllegalArgumentException("replay " + symbol + ": message " + (i + 1) + " is earlier than the one before");
            }
        }
    }

    /**
     * Parses a LOBSTER message file: per line Time (seconds after midnight, decimals up to
     * nanoseconds), Event Type, Order ID, Size, Price (× 10000), Direction (1 buy, -1 sell). Blank
     * lines are skipped. Each time is shifted by {@code offset} and must stay within the day.
     *
     * @throws IllegalArgumentException naming the line that is not a valid message
     */
    public static List<Message> lobster(String text, Duration offset) {
        Duration shift = offset == null ? Duration.ZERO : offset;
        List<Message> out = new ArrayList<>();
        String[] lines = text.split("\r?\n");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.isEmpty()) continue;
            String[] cells = line.split(",");
            try {
                if (cells.length != 6) throw new IllegalArgumentException("expected 6 columns, got " + cells.length);
                BigDecimal seconds = new BigDecimal(cells[0].trim());
                if (seconds.stripTrailingZeros().scale() > 9) {
                    throw new IllegalArgumentException("time " + cells[0].trim() + " has more than 9 decimals");
                }
                BigDecimal shifted = seconds.movePointRight(9).add(BigDecimal.valueOf(shift.getSeconds()).movePointRight(9))
                    .add(BigDecimal.valueOf(shift.getNano()));
                if (shifted.signum() < 0 || shifted.compareTo(BigDecimal.valueOf(Duration.ofDays(1).toNanos())) >= 0) {
                    throw new IllegalArgumentException("time " + cells[0].trim() + (shift.isZero() ? "" : " shifted by " + shift)
                        + " is not within the day");
                }
                int type = Integer.parseInt(cells[1].trim());
                long id = Long.parseLong(cells[2].trim());
                long size = Long.parseLong(cells[3].trim());
                long raw = Long.parseLong(cells[4].trim());
                int direction = Integer.parseInt(cells[5].trim());
                if (direction != 1 && direction != -1) throw new IllegalArgumentException("direction must be 1 or -1");
                BigDecimal price = type == 7 ? BigDecimal.valueOf(raw) : decimal(raw);
                out.add(new Message(LocalTime.ofNanoOfDay(shifted.longValueExact()), type, id, size, price, direction == 1 ? Side.BUY : Side.SELL));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("line " + (i + 1) + ": " + e.getMessage(), e);
            }
        }
        return out;
    }

    /** Writes messages back as LOBSTER lines (times as they are, so with any offset already applied). */
    public static String lobster(List<Message> messages) {
        StringBuilder out = new StringBuilder();
        for (Message m : messages) {
            BigDecimal seconds = BigDecimal.valueOf(m.time().toNanoOfDay(), 9).stripTrailingZeros();
            if (seconds.scale() < 0) seconds = seconds.setScale(0);
            long raw = m.type() == 7 ? m.price().longValueExact() : m.price().movePointRight(4).longValueExact();
            out.append(seconds.toPlainString()).append(',').append(m.type()).append(',').append(m.orderId()).append(',')
                .append(m.size()).append(',').append(raw).append(',').append(m.side() == Side.BUY ? 1 : -1).append('\n');
        }
        return out.toString();
    }

    private static BigDecimal decimal(long raw) {
        if (raw <= 0) throw new IllegalArgumentException("price must be above zero, got " + raw);
        BigDecimal price = BigDecimal.valueOf(raw, 4).stripTrailingZeros();
        return price.scale() < 0 ? price.setScale(0) : price;
    }
}
