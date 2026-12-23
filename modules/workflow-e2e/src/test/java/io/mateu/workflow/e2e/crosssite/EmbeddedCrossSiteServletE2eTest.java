package io.mateu.workflow.e2e.crosssite;

import io.mateu.workflow.e2e.support.E2eConfig;
import io.mateu.workflow.e2e.support.E2eTestApplication;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

@SpringBootTest(classes = E2eTestApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.main.web-application-type=servlet", "spring.autoconfigure.exclude=", "workflow.message-api.allow-anonymous=true", "spring.mvc.servlet.path=/svc"})
@Import(E2eConfig.class)
class EmbeddedCrossSiteServletE2eTest extends EmbeddedCrossSitePaths {
    @Override String context() { return ""; }
    @Override String servlet() { return "/svc"; }
}
