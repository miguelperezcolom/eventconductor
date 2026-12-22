// basedir is the test folder; the generated project is in project/<artifactId>
basedir = new File(basedir, "project/greetings-worker")
def lib = new File(basedir, 'target/quarkus-app/lib/main')
assert lib.isDirectory()
def spring = lib.listFiles().findAll { it.name.startsWith('org.springframework') }
assert spring.isEmpty() : "Spring jars: ${spring*.name}"
assert lib.listFiles().any { it.name.contains('worker-remote') }
assert !new File(basedir, 'frameworks').exists()
