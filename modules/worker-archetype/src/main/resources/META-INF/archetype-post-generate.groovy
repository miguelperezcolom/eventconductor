// Keeps the chosen framework's sources (frameworks/<framework>/…) in the project and drops the others.
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

def framework = request.properties.get('framework')
Path project = Path.of(request.outputDirectory, request.artifactId)
Path frameworks = project.resolve('frameworks')
Path chosen = frameworks.resolve(framework)
if (!Files.isDirectory(chosen)) {
    throw new IllegalArgumentException("Unknown framework '${framework}': use spring-boot, java, micronaut or quarkus")
}
Files.walk(chosen).filter { Files.isRegularFile(it) }.each { file ->
    Path target = project.resolve(chosen.relativize(file))
    Files.createDirectories(target.parent)
    Files.move(file, target, StandardCopyOption.REPLACE_EXISTING)
}
Files.walk(frameworks).sorted(Comparator.reverseOrder()).each { Files.delete(it) }
Files.move(project.resolve('gitignore'), project.resolve('.gitignore'))
