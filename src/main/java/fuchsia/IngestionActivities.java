package fuchsia;

import io.temporal.activity.ActivityInterface;
import java.util.List;

@ActivityInterface
public interface IngestionActivities {
    List<String> findNewFiles(String sourceDir);
    void storeFile(String sourceDir, String fileName);
}
