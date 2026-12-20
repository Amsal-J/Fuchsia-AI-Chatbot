package fuchsia;

import io.temporal.activity.ActivityInterface;
import io.temporal.activity.ActivityMethod;
import java.util.List;

@ActivityInterface
public interface EmbeddingActivities {

    /**
     * Ids of up to batchSize approved qa_entries (process_status = 'processed')
     * whose fingerprint isn't in qa_embeddings yet. Read-only: nothing is marked.
     */
    // TODO: declare findUnembeddedEntries, taking the batch size, returning a List of ids (String)
    @ActivityMethod 
    List<String> findUnembeddedEntries(int batchSize);


    /**
     * Loads those entries, embeds them all in ONE client call, and stores them.
     * Returns how many NEW rows went in (fingerprints already present are skipped).
     */
    // TODO: declare embedEntries, taking the List of ids, returning the count
    @ActivityMethod 
    int embedEntries(List<String> ids);
}