// basedir is the test folder; the generated project is in project/<artifactId>
basedir = new File(basedir, "project/greetings-worker")
assert new File(basedir, 'target/greetings-worker-0.1.0-SNAPSHOT.jar').isFile()
assert new File(basedir, 'src/main/java/com/example/greetings/Tasks.java').text.contains('"greetings"')
assert !new File(basedir, 'frameworks').exists()
