#set( $d = '$' )
package ${package};

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class WorkerTest {

    @Test
    void placeholdersTakeTheEnvironmentOrTheirDefault() {
        assertEquals("http://localhost:8080", Worker.resolve("${d}{NO_SUCH_VARIABLE_HERE:http://localhost:8080}"));
        assertEquals("", Worker.resolve("${d}{NO_SUCH_VARIABLE_HERE:}"));
        assertEquals(System.getenv("PATH"), Worker.resolve("${d}{PATH:none}"));
    }

    @Test
    void itsTasksAreRegistered() {
        assertEquals(List.of("say-hello"), Tasks.all().stream().map(t -> t.id()).toList());
    }
}
