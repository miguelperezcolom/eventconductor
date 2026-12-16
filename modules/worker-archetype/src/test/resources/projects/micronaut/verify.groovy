// basedir is the test folder; the generated project is in project/<artifactId>
basedir = new File(basedir, "project/greetings-worker")
import java.util.zip.ZipFile
def jar = new File(basedir, 'target/greetings-worker-0.1.0-SNAPSHOT.jar')
assert jar.isFile()
def spring = new ZipFile(jar).entries().toList().findAll { it.name.startsWith('org/springframework/') }
assert spring.isEmpty() : "Spring classes in the jar: ${spring.take(5)*.name}"
assert new File(basedir, 'src/main/java/com/example/greetings/RemoteWorkerService.java').isFile()
assert !new File(basedir, 'frameworks').exists()
