package fuchsia;

import io.temporal.activity.ActivityInterface;
import io.temporal.activity.ActivityMethod;
import java.util.List;

@ActivityInterface
public interface AnswerActivities {

    /**
     * Embeds the question and returns the closest stored pairs, best first, without the weak matches.
     * Empty list = nothing close enough. One activity, so the 1536 numbers never go into Temporal's history.
     */
    @ActivityMethod
    List<RetrievedPair> findSimilarPairs(String question);

    /** Has the model write a reply from those pairs only. Gives the fallback if it answers NO_ANSWER. */
    @ActivityMethod
    AnswerReply writeReply(String question, List<RetrievedPair> pairs);
}