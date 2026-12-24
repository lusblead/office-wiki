package wiki.workbench;

import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Explicit directory entry; Spring's root welcome-page handling does not apply to /ui/. */
@RestController
public final class WorkbenchPageController {
    @GetMapping({"/ui", "/ui/"})
    public ResponseEntity<Resource> index() {
        Resource index = new ClassPathResource("static/ui/index.html");
        return index.exists() ? ResponseEntity.ok().contentType(MediaType.TEXT_HTML).body(index) : ResponseEntity.notFound().build();
    }
}
