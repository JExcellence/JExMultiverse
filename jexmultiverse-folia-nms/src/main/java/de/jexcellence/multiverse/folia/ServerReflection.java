package de.jexcellence.multiverse.folia;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.AccessibleObject;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.stream.Collectors;

/**
 * Reflective access to server classes. Whatever is missing fails with a {@link NmsWorldLoadException}
 * that names the class and member.
 */
final class ServerReflection {

    private ServerReflection() {
    }

    /** A bound method; the target is {@code null} for static methods. */
    record Call(@NotNull Method method) {

        @Nullable Object on(@Nullable Object target, Object... args) {
            try {
                return method.invoke(target, args);
            } catch (final InvocationTargetException ex) {
                throw failed(method.getDeclaringClass(), method.getName(), ex.getCause());
            } catch (final IllegalAccessException ex) {
                throw failed(method.getDeclaringClass(), method.getName(), ex);
            }
        }
    }

    /** A bound constructor. */
    record Create(@NotNull Constructor<?> constructor) {

        @NotNull Object with(Object... args) {
            try {
                return constructor.newInstance(args);
            } catch (final InvocationTargetException ex) {
                throw failed(constructor.getDeclaringClass(), "constructor", ex.getCause());
            } catch (final InstantiationException | IllegalAccessException ex) {
                throw failed(constructor.getDeclaringClass(), "constructor", ex);
            }
        }
    }

    /** A bound field; the target is {@code null} for static fields. */
    record Read(@NotNull Field field) {

        @Nullable Object of(@Nullable Object target) {
            try {
                return field.get(target);
            } catch (final IllegalAccessException ex) {
                throw failed(field.getDeclaringClass(), field.getName(), ex);
            }
        }
    }

    static @NotNull Class<?> type(@NotNull String name) {
        try {
            return Class.forName(name);
        } catch (final ClassNotFoundException ex) {
            throw new NmsWorldLoadException("server class " + name + " not found", ex);
        }
    }

    static @NotNull Call call(@NotNull Class<?> owner, @NotNull String name, Class<?>... parameters) {
        try {
            return new Call(owner.getMethod(name, parameters));
        } catch (final NoSuchMethodException notPublic) {
            try {
                return new Call(open(owner.getDeclaredMethod(name, parameters)));
            } catch (final NoSuchMethodException ex) {
                throw new NmsWorldLoadException("server method " + owner.getName() + "#" + name
                        + describe(parameters) + " not found", ex);
            }
        }
    }

    static @NotNull Create create(@NotNull Class<?> owner, Class<?>... parameters) {
        try {
            return new Create(open(owner.getDeclaredConstructor(parameters)));
        } catch (final NoSuchMethodException ex) {
            throw new NmsWorldLoadException("server constructor " + owner.getName() + describe(parameters)
                    + " not found", ex);
        }
    }

    static @NotNull Read read(@NotNull Class<?> owner, @NotNull String name) {
        try {
            return new Read(open(owner.getDeclaredField(name)));
        } catch (final NoSuchFieldException ex) {
            throw new NmsWorldLoadException("server field " + owner.getName() + "#" + name + " not found", ex);
        }
    }

    private static <T extends AccessibleObject & Member> @NotNull T open(@NotNull T member) {
        if (!Modifier.isPublic(member.getModifiers())) {
            member.setAccessible(true);
        }
        return member;
    }

    private static @NotNull String describe(@NotNull Class<?>[] parameters) {
        return Arrays.stream(parameters).map(Class::getSimpleName).collect(Collectors.joining(", ", "(", ")"));
    }

    private static @NotNull NmsWorldLoadException failed(@NotNull Class<?> owner, @NotNull String member,
                                                         @NotNull Throwable cause) {
        return new NmsWorldLoadException(owner.getSimpleName() + "#" + member + " failed: " + cause, cause);
    }
}
