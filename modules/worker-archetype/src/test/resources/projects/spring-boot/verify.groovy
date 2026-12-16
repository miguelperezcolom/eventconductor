// basedir is the test folder; the generated project is in project/<artifactId>
basedir = new File(basedir, "project/greetings-worker")
assert new File(basedir, 'target/greetings-worker-0.1.0-SNAPSHOT.jar').isFile()
assert new File(basedir, 'src/main/java/com/example/greetings/Tasks.java').text.contains('"greetings"')
assert !new File(basedir, 'frameworks').exists()
// stepId / stepVersion / handler name the example task
def tasks = new File(basedir, 'src/main/java/com/example/greetings/Tasks.java').text
assert tasks.contains('new TaskRegistration<>("charge-card", 2, "greetings", ChargeCard.In.class')
assert tasks.contains('chargeCardTask(ChargeCard handler)')
assert new File(basedir, 'src/test/java/com/example/greetings/ChargeCardTest.java').isFile()
