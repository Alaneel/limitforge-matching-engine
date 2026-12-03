package com.trading.model;

import java.math.BigDecimal;
import java.time.LocalTime;

/**
 * Represents a completed transaction between two parties
 */
public class Transaction {
    private final String fromClientId;
    private final String toClientId;
    private final String instrumentId;
    private final int quantity;
    private final BigDecimal price;
    private final LocalTime time;
    private final String sellOrderId;
    private final String buyOrderId;

    /** A historical transaction with no source-order information. */
    public Transaction(String fromClientId, String toClientId, String instrumentId,
                      int quantity, BigDecimal price, LocalTime time) {
        this(fromClientId, toClientId, instrumentId, quantity, price, time, null, null);
    }

    /** Capture both matched sides now; never retain mutable orders or infer IDs from clients. */
    public static Transaction fromMatch(Order sellOrder, Order buyOrder, int quantity,
                                        BigDecimal price, LocalTime time) {
        return new Transaction(sellOrder.getClientId(), buyOrder.getClientId(),
            sellOrder.getInstrumentId(), quantity, price, time,
            sellOrder.getOrderId(), buyOrder.getOrderId());
    }

    private Transaction(String fromClientId, String toClientId, String instrumentId,
                       int quantity, BigDecimal price, LocalTime time,
                       String sellOrderId, String buyOrderId) {
        this.fromClientId = fromClientId;
        this.toClientId = toClientId;
        this.instrumentId = instrumentId;
        this.quantity = quantity;
        this.price = price;
        this.time = time;
        this.sellOrderId = sellOrderId;
        this.buyOrderId = buyOrderId;
    }

    public String getSellOrderId() {
        return sellOrderId;
    }

    public String getBuyOrderId() {
        return buyOrderId;
    }

    public String getFromClientId() {
        return fromClientId;
    }

    public String getToClientId() {
        return toClientId;
    }

    public String getInstrumentId() {
        return instrumentId;
    }

    public int getQuantity() {
        return quantity;
    }

    public BigDecimal getPrice() {
        return price;
    }

    public LocalTime getTime() {
        return time;
    }

    @Override
    public String toString() {
        return "Transaction{" +
                "from='" + fromClientId + '\'' +
                ", to='" + toClientId + '\'' +
                ", instrument='" + instrumentId + '\'' +
                ", quantity=" + quantity +
                ", price=" + price +
                ", time=" + time +
                '}';
    }
}
