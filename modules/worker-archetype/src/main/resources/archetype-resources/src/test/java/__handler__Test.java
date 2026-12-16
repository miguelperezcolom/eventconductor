package ${package};

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ${handler}Test {

    @Test
    void greetsByName() throws Exception {
        assertEquals("Hola, Ana", new ${handler}().handle(new ${handler}.In("Ana"), null).greeting());
    }
}
