package com.orbita.ide;

import java.lang.reflect.Field;
import java.util.HashSet;

public final class ActivityRequestsTest {
    public static void main(String[] args) throws IllegalAccessException {
        HashSet<Integer> codes = new HashSet<>();
        for (Field field : OrbitActivityRequests.class.getDeclaredFields()) {
            if (!codes.add(field.getInt(null))) {
                throw new AssertionError("Duplicate callback request code: " + field.getName());
            }
        }
        System.out.println("Activity request codes are unique.");
    }
}
