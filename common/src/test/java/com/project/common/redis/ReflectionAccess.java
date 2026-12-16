package com.project.common.redis;

import java.lang.reflect.Field;

/** 시험용 — 공개 게터가 없는 필드 읽기. [JA] テスト用 — 公開ゲッターのないフィールドを読む */
final class ReflectionAccess {
    private ReflectionAccess() {
    }

    static Object get(Object target, String field) {
        try {
            Field f = target.getClass().getDeclaredField(field);
            f.setAccessible(true);
            return f.get(target);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}
