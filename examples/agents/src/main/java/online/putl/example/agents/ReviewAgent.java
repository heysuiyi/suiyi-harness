package online.putl.example.agents;

import online.putl.harness.agent.Agent;
import online.putl.harness.core.RunResult;

@Agent
interface ReviewAgent {
    record ArticleReview(RunResult.Status status, String report) {}

    ArticleReview review(Article.Access draft);
}
