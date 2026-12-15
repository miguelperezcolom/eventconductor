package ${package};

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SayHelloTest {

    @Test
    void greetsByName() throws Exception {
        assertEquals("Hola, Ana", new SayHello().handle(new SayHello.In("Ana"), null).greeting());
    }
}
