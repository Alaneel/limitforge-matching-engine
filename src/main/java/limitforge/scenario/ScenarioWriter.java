package limitforge.scenario;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import limitforge.core.Instrument;
import limitforge.core.NewOrder;
import limitforge.core.OrderType;
import limitforge.core.Participant;
import limitforge.core.Side;
import limitforge.core.VenueConfig;

/** Writes a configuration and a list of steps back out as a scenario file that {@link ScenarioParser} reads. */
public final class ScenarioWriter {
    private ScenarioWriter() {
    }

    public static String write(String name, String description, VenueConfig config, List<Step> steps) {
        ObjectNode root = Json.object();
        root.put("name", name);
        if (description != null) root.put("description", description);
        ObjectNode venue = root.putObject("venue");
        venue.put("start", Json.time(config.startTime()));
        venue.put("open", Json.time(config.schedule().open()));
        venue.put("closingCall", Json.time(config.schedule().closingCall()));
        venue.put("close", Json.time(config.schedule().close()));
        if (config.schedule().preMarket() != null) venue.put("preMarket", Json.time(config.schedule().preMarket()));
        if (config.schedule().postMarket() != null) venue.put("postMarket", Json.time(config.schedule().postMarket()));
        venue.put("stp", config.defaultStpMode().name());
        venue.put("autoRegister", config.autoRegister());
        if (config.calendar().firstDate() != null) venue.put("date", config.calendar().firstDate().toString());
        if (!config.calendar().holidays().isEmpty()) {
            ArrayNode holidays = venue.putArray("holidays");
            config.calendar().holidays().stream().sorted().forEach(date -> holidays.add(date.toString()));
        }
        if (config.circuitBreakerIndex() != null) venue.putObject("circuitBreaker").put("index", config.circuitBreakerIndex());
        if (config.auctionCutoffs().any()) {
            ObjectNode cutoffs = venue.putObject("cutoffs");
            var c = config.auctionCutoffs();
            java.util.Map<String, java.time.Duration> values = new java.util.LinkedHashMap<>();
            values.put("marketOnOpen", c.marketOnOpen());
            values.put("limitOnOpen", c.limitOnOpen());
            values.put("cancelOnOpen", c.cancelOnOpen());
            values.put("marketOnClose", c.marketOnClose());
            values.put("limitOnClose", c.limitOnClose());
            values.put("cancelOnClose", c.cancelOnClose());
            values.forEach((key, value) -> {
                if (value != null) cutoffs.put(key, value.toMillis() + "ms");
            });
        }
        if (config.priceProtection().any()) {
            ObjectNode protection = venue.putObject("priceProtection");
            band(protection, "marketCollar", config.priceProtection().marketCollar());
            band(protection, "limitProtection", config.priceProtection().limitProtection());
        }
        if (!config.calendar().earlyCloses().isEmpty()) {
            ObjectNode early = venue.putObject("earlyCloses");
            config.calendar().earlyCloses().forEach((date, close) -> early.put(date.toString(), Json.time(close)));
        }
        ArrayNode instruments = root.putArray("instruments");
        for (Instrument instrument : config.instruments()) {
            ObjectNode node = instruments.addObject();
            node.put("symbol", instrument.symbol());
            if (instrument.tickTable() == null) {
                node.put("tick", instrument.tickSize());
            } else {
                ObjectNode ticks = node.putObject("ticks");
                instrument.tickTable().forEach((from, tick) -> ticks.put(from.toPlainString(), tick));
            }
            node.put("lot", instrument.lotSize());
            if (instrument.currency() != null) node.put("currency", instrument.currency());
            if (instrument.referencePrice() != null) node.put("reference", instrument.referencePrice());
            if (instrument.collarPercent() != null) node.put("collarPercent", instrument.collarPercent());
            if (instrument.dynamicRangePercent() != null) node.put("dynamicRangePercent", instrument.dynamicRangePercent());
            if (instrument.staticRangePercent() != null) node.put("staticRangePercent", instrument.staticRangePercent());
            if (instrument.interruption() != null) node.put("interruption", instrument.interruption().toMillis() + "ms");
            if (instrument.luldTier() != null) node.put("luld", instrument.luldTier());
            if (instrument.roundLot() != instrument.lotSize()) node.put("roundLot", instrument.roundLot());
        }
        if (!config.participants().isEmpty()) {
            ArrayNode participants = root.putArray("participants");
            for (Participant participant : config.participants()) {
                ObjectNode node = participants.addObject();
                node.put("id", participant.id());
                if (!participant.stpGroup().equals(participant.id())) node.put("stpGroup", participant.stpGroup());
                if (participant.stpMode() != null) node.put("stp", participant.stpMode().name());
                if (participant.positionCheck()) node.put("positionCheck", true);
                if (!participant.currencies().isEmpty()) {
                    ArrayNode currencies = node.putArray("currencies");
                    participant.currencies().forEach(currencies::add);
                }
                if (participant.maxOrderQty() > 0) node.put("maxOrderQty", participant.maxOrderQty());
                if (participant.maxMessagesPerSecond() > 0) {
                    node.put("maxMessagesPerSecond", participant.maxMessagesPerSecond());
                }
                if (!participant.positions().isEmpty()) {
                    ObjectNode positions = node.putObject("positions");
                    participant.positions().forEach(positions::put);
                }
                limitforge.core.RiskLimits risk = participant.risk();
                if (risk.any() || risk.cancelOnBreach()) {
                    ObjectNode limits = node.putObject("risk");
                    if (risk.maxOrderNotional() != null) limits.put("maxOrderNotional", risk.maxOrderNotional().toPlainString());
                    if (risk.creditLimit() != null) limits.put("creditLimit", risk.creditLimit().toPlainString());
                    if (risk.cancelOnBreach()) limits.put("cancelOnBreach", true);
                    if (risk.maxDuplicates() > 0) {
                        limits.put("maxDuplicates", risk.maxDuplicates());
                        limits.put("duplicateWindow", risk.duplicateWindow().toMillis() + "ms");
                    }
                    if (!risk.restrictedSymbols().isEmpty()) {
                        ArrayNode symbols = limits.putArray("restrictedSymbols");
                        risk.restrictedSymbols().forEach(symbols::add);
                    }
                }
                limitforge.core.QuoteProtection protection = participant.quoteProtection();
                if (protection != null) {
                    ObjectNode limits = node.putObject("quoteProtection");
                    limits.put("window", protection.window().toMillis() + "ms");
                    if (protection.volume() > 0) limits.put("volume", protection.volume());
                    if (protection.fills() > 0) limits.put("fills", protection.fills());
                    if (protection.percent() > 0) limits.put("percent", protection.percent());
                }
            }
        }
        if (!config.flows().isEmpty()) {
            ArrayNode flows = root.putArray("flows");
            for (limitforge.core.Flow flow : config.flows()) {
                ObjectNode node = flows.addObject();
                node.put("symbol", flow.symbol());
                node.put("every", flow.every().toMillis() + "ms");
                node.put("seed", flow.seed());
                if (flow.mid() != null) node.put("mid", flow.mid());
                node.put("levels", flow.levels());
                node.put("spread", flow.spreadTicks());
                node.put("volatility", flow.volatilityTicks());
                node.putArray("lots").add(flow.minLots()).add(flow.maxLots());
                node.put("takers", flow.takerProbability());
                node.put("maker", flow.maker());
                node.put("taker", flow.taker());
            }
        }
        if (!config.replays().isEmpty()) {
            ArrayNode replays = root.putArray("replays");
            for (limitforge.core.Replay replay : config.replays()) {
                ObjectNode node = replays.addObject();
                node.put("symbol", replay.symbol());
                if (replay.source() != null) {
                    // The file is read again on replay; its messages are not copied into the journal.
                    node.put("file", replay.source());
                    if (!replay.offset().isZero()) node.put("offset", replay.offset().toMillis() + "ms");
                } else {
                    node.put("messages", limitforge.core.Replay.lobster(replay.messages()));
                }
                node.put("maker", replay.maker());
                node.put("taker", replay.taker());
                if (replay.day() != 1) node.put("day", replay.day());
                if (replay.executions() != limitforge.core.Replay.Executions.TRADE) node.put("executions", replay.executions().name());
            }
        }
        ArrayNode out = root.putArray("steps");
        for (Step step : steps) out.add(step(step));
        try {
            return Json.YAML.writeValueAsString(root);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static ObjectNode step(Step step) {
        ObjectNode node = Json.object();
        if (step.at() != null) node.put("at", Json.time(step.at()));
        Command command = step.command();
        if (command instanceof Command.Submit submit) {
            NewOrder order = submit.order();
            ObjectNode body = node.putObject(order.side() == Side.BUY ? "buy" : "sell");
            body.put("id", order.clOrdId());
            body.put("by", order.participant());
            body.put("symbol", order.symbol());
            body.put("qty", order.quantity());
            if (order.price() != null) body.put("price", order.price());
            if (order.orderType() == OrderType.LIMIT && order.price() == null) body.put("type", "LIMIT");
            if (order.orderType() == OrderType.MARKET && order.price() != null) body.put("type", "MARKET");
            body.put("tif", order.timeInForce().name());
            if (order.stpMode() != null) body.put("stp", order.stpMode().name());
            if (order.displayQty() != 0) body.put("display", order.displayQty());
            if (order.minQty() != 0) body.put("minQty", order.minQty());
            if (order.postOnly()) body.put("postOnly", true);
            if (order.hidden()) body.put("hidden", true);
            if (order.extendedHours()) body.put("extendedHours", true);
            if (order.shortSale() != null) {
                if (order.shortSale() == limitforge.core.ShortSale.SHORT) body.put("short", true);
                else body.put("short", "exempt");
            }
            if (order.expireTime() != null) body.put("expire", Json.time(order.expireTime()));
            if (order.expireDay() != null) body.put("expireDay", order.expireDay());
            if (order.stopPrice() != null) body.put("stop", order.stopPrice());
            if (order.orderType() == OrderType.MIDPOINT_PEG) {
                body.put("type", order.orderType().name());
            } else if (order.orderType().isStop() != (order.stopPrice() != null)
                || (order.orderType() == OrderType.STOP_LIMIT && order.price() == null)
                || (order.orderType() == OrderType.STOP && order.price() != null)) {
                body.put("type", order.orderType().name()); // only when it differs from what the fields imply
            }
        } else if (command instanceof Command.Cancel cancel) {
            ObjectNode body = node.putObject("cancel");
            body.put("id", cancel.clOrdId());
            body.put("by", cancel.participant());
            if (cancel.as() != null) body.put("as", cancel.as());
        } else if (command instanceof Command.Amend amend) {
            ObjectNode body = node.putObject("amend");
            body.put("id", amend.clOrdId());
            body.put("by", amend.participant());
            body.put("as", amend.as());
            if (amend.quantity() != null) body.put("qty", amend.quantity());
            if (amend.price() != null) body.put("price", amend.price());
            if (amend.stopPrice() != null) body.put("stop", amend.stopPrice());
        } else if (command instanceof Command.Halt halt) {
            node.put("halt", halt.symbol());
        } else if (command instanceof Command.Resume resume) {
            node.put("resume", resume.symbol());
        } else if (command instanceof Command.RestrictShortSales restrict) {
            node.put("restrictShortSales", restrict.symbol());
        } else if (command instanceof Command.MarketWideHalt halt) {
            node.put("marketWideHalt", halt.level());
        } else if (command instanceof Command.Block block) {
            ObjectNode body = node.putObject("block");
            body.put("by", block.participant());
            if (block.cancel()) body.put("cancel", true);
        } else if (command instanceof Command.Unblock unblock) {
            node.putObject("unblock").put("by", unblock.participant());
        } else if (command instanceof Command.NextDay) {
            node.put("nextDay", true);
        } else if (command instanceof Command.Bust bust) {
            node.put("bust", bust.tradeId());
        } else if (command instanceof Command.Correct correct) {
            ObjectNode body = node.putObject("correct");
            body.put("trade", correct.tradeId());
            body.put("price", correct.price().toPlainString());
        } else if (command instanceof Command.FailNext fail) {
            ObjectNode body = node.putObject("failNext");
            body.put("by", fail.participant());
            body.put("count", fail.count());
            if (fail.text() != null) body.put("text", fail.text());
        } else if (command instanceof Command.CancelAll all) {
            ObjectNode body = node.putObject("cancelAll");
            body.put("by", all.participant());
            if (all.reason() != limitforge.core.CancelReason.ADMIN) body.put("reason", all.reason().name());
            if (all.symbol() != null) body.put("symbol", all.symbol());
            if (all.side() != null) body.put("side", all.side().name());
        } else if (command instanceof Command.Quote quote) {
            ObjectNode body = node.putObject("quote");
            body.put("by", quote.participant());
            body.put("id", quote.quoteId());
            if (quote.reset()) body.put("reset", true);
            com.fasterxml.jackson.databind.node.ArrayNode entries = body.putArray("entries");
            for (limitforge.core.QuoteEntry entry : quote.entries()) {
                ObjectNode e = entries.addObject();
                e.put("symbol", entry.symbol());
                e.put("id", entry.entryId());
                if (entry.bidPrice() != null) e.put("bid", entry.bidPrice().toPlainString());
                if (entry.bidSize() != null) e.put("bidSize", entry.bidSize());
                if (entry.offerPrice() != null) e.put("offer", entry.offerPrice().toPlainString());
                if (entry.offerSize() != null) e.put("offerSize", entry.offerSize());
            }
        } else if (command instanceof Command.CancelQuotes cancel) {
            ObjectNode body = node.putObject("cancelQuotes");
            body.put("by", cancel.participant());
            if (!cancel.symbols().isEmpty()) {
                com.fasterxml.jackson.databind.node.ArrayNode symbols = body.putArray("symbols");
                cancel.symbols().forEach(symbols::add);
            }
            if (cancel.reason() != limitforge.core.CancelReason.MASS_CANCEL) body.put("reason", cancel.reason().name());
        } else if (command instanceof Command.Expect expect) {
            node.set("expect", expect.spec());
        }
        return node;
    }

    private static void band(ObjectNode parent, String key, limitforge.core.PriceProtection.Band band) {
        if (band == null) return;
        ObjectNode node = parent.putObject(key);
        if (band.percent() != null) node.put("percent", band.percent().toPlainString());
        if (band.minimum().signum() != 0) node.put("minimum", band.minimum().toPlainString());
        if (band.tiered()) node.put("tiered", true);
        if (band.atThreshold()) node.put("atThreshold", true);
        if (band.lastSaleFallback()) node.put("lastSaleFallback", true);
        if (band.regularHoursOnly()) node.put("regularHoursOnly", true);
    }
}
