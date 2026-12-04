package limitforge.core;

public enum OrderStatus {
    NEW, PARTIALLY_FILLED, FILLED, CANCELLED, EXPIRED;

    public boolean isDone() {
        return this == FILLED || this == CANCELLED || this == EXPIRED;
    }
}
