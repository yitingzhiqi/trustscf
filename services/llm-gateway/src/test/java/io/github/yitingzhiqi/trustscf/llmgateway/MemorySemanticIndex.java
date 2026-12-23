package io.github.yitingzhiqi.trustscf.llmgateway;

import java.time.Duration;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class MemorySemanticIndex implements SemanticIndex {

    record Question(float[] vector, String text) {
    }

    final Map<String, Map<String, Question>> scopes = new LinkedHashMap<>();

    @Override
    public boolean exists(String scope) {
        return scopes.containsKey(scope);
    }

    @Override
    public List<Candidate> nearest(String scope, float[] vector, int count) {
        return scopes.get(scope).entrySet().stream()
                .map(e -> new Candidate(e.getKey(), e.getValue().text(), cosine(vector, e.getValue().vector())))
                .sorted(Comparator.comparingDouble(Candidate::similarity).reversed()).limit(count).toList();
    }

    @Override
    public void add(String scope, float[] vector, String answerKey, String question, int maxEntries, Duration ttl) {
        scopes.computeIfAbsent(scope, k -> new LinkedHashMap<>()).put(answerKey, new Question(vector, question));
    }

    @Override
    public void remove(String scope, String answerKey) {
        scopes.get(scope).remove(answerKey);
    }

    private static double cosine(float[] a, float[] b) {
        double dot = 0;
        double left = 0;
        double right = 0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            left += a[i] * a[i];
            right += b[i] * b[i];
        }
        return dot / Math.sqrt(left * right);
    }
}
