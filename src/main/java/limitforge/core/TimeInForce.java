package limitforge.core;

/**
 * Validity of an order. {@code AT_THE_OPEN} orders only take part in the opening auction;
 * {@code AT_THE_CLOSE} orders (market-on-close / limit-on-close) only take part in the closing
 * auction and stay hidden until the closing call starts. {@code GTD} orders expire at their expire
 * time on the virtual clock; if that is after the close they survive it, like {@code GTC}.
 */
public enum TimeInForce {
    DAY, GTC, IOC, FOK, AT_THE_OPEN, AT_THE_CLOSE, GTD
}
