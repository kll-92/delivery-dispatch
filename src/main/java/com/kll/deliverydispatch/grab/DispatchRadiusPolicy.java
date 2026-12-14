package com.kll.deliverydispatch.grab;

import java.util.function.IntUnaryOperator;

final class DispatchRadiusPolicy {
    static final int MIN_RIDERS = 5;

    private DispatchRadiusPolicy() {}

    static int next(int radius) {
        return switch (radius) {
            case 1 -> 3;
            case 3, 5 -> 5;
            default -> throw new IllegalArgumentException("未知匹配半径");
        };
    }

    static int first(IntUnaryOperator countWithin) {
        int radius = 1;
        while (radius < 5 && countWithin.applyAsInt(radius) < MIN_RIDERS) radius = next(radius);
        return radius;
    }
}
