package org.yanoproject.x.framework.cardano;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectExecutor;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The plugin facade of an effect-executor product forwards every method of {@link AppEffectExecutor}: a default it
 * does not override answers the interface's default instead of the product's (ADR-072 D8: a product's public
 * document).
 */
class EffectExecutorKindBindingTest {
    @Test
    void theProductFacadeForwardsEveryExecutorMethod() throws Exception {
        Class<?> facade = Class.forName(EffectExecutorKindBinding.class.getName() + "$EffectExecutorFacade");
        for (Method method : AppEffectExecutor.class.getMethods()) {
            if (Modifier.isStatic(method.getModifiers())) continue;
            assertThat(Arrays.stream(facade.getDeclaredMethods()).anyMatch(declared ->
                    declared.getName().equals(method.getName())
                            && Arrays.equals(declared.getParameterTypes(), method.getParameterTypes())))
                    .as("the facade forwards " + method.getName()).isTrue();
        }
    }
}
