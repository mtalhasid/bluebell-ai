package com.bluebell.evaluation;

import com.bluebell.BluebellApplication;
import com.bluebell.config.GroqProperties;
import com.bluebell.config.RagProperties;
import com.bluebell.config.UpstashVectorProperties;
import com.bluebell.dto.external.GroqRequest;
import com.bluebell.dto.response.RetrievedChunk;
import com.bluebell.entity.Document;
import com.bluebell.entity.DocumentStatus;
import com.bluebell.entity.User;
import com.bluebell.repository.DocumentRepository;
import com.bluebell.repository.UserRepository;
import com.bluebell.service.llm.LlmService;
import com.bluebell.service.llm.PromptTemplates;
import com.bluebell.service.document.DocumentIngestionService;
import com.bluebell.service.rag.VectorStoreService;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.data.redis.core.StringRedisTemplate;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

public final class RetrievalEvaluationRunner {

    private static final int GROQ_TOKENS_PER_MINUTE = 8_000;
    private static final int EVALUATION_REPHRASE_MAX_TOKENS = 256;
    private static final long DOCUMENT_READY_TIMEOUT_SECONDS = 180;
    private static final double[] THRESHOLDS = {
            0.45, 0.50, 0.55, 0.58, 0.60, 0.62, 0.65, 0.66, 0.67, 0.68, 0.69, 0.70
    };
    private static final List<String> ANSWER_CHECK_OFF_TOPIC_IDS =
            List.of("O06", "O07", "O08", "O09", "O10", "O11");
    private static final List<String> ANSWER_CHECK_RELEVANT_IDS =
            List.of("R01", "R05", "R07", "R10", "R11", "R12", "R13", "R16", "R18");
    private static final List<Question> HELD_OUT_OFF_TOPIC = List.of(
            new Question("H01", "What is the refund policy for a Samsung phone?",
                    "", "", "off_topic", "any", "held-out"),
            new Question("H02", "How much is the deposit for a hotel booking?",
                    "", "", "off_topic", "any", "held-out"),
            new Question("H03", "What is the sick leave policy at Microsoft?",
                    "", "", "off_topic", "any", "held-out"),
            new Question("H04", "What is the integral of ln(x)?",
                    "", "", "off_topic", "any", "held-out"));

    private RetrievalEvaluationRunner() {}

    public static void main(String[] args) {
        ConfigurableApplicationContext context = null;
        try {
            String[] applicationArgs = new String[args.length + 2];
            applicationArgs[0] = "--app.document-recovery.enabled=false";
            applicationArgs[1] = "--logging.level.org.hibernate.orm.connections.pooling=ERROR";
            System.arraycopy(args, 0, applicationArgs, 2, args.length);
            context = new SpringApplicationBuilder(BluebellApplication.class)
                    .web(WebApplicationType.NONE)
                    .run(applicationArgs);
            new RetrievalEvaluationRunner().run(context);
        } catch (Exception e) {
            System.err.println("Retrieval evaluation failed (" + e.getClass().getSimpleName() + ").");
            throw new IllegalStateException("Retrieval evaluation did not complete.");
        } finally {
            if (context != null) {
                context.close();
            }
            Schedulers.shutdownNow();
        }
    }

    private void run(ConfigurableApplicationContext context) throws Exception {
        Path repositoryRoot = Path.of("").toAbsolutePath();
        Path inputDirectory = repositoryRoot.resolve(Path.of("docs", "test"));
        Path questionsPath = inputDirectory.resolve("questions.csv");
        if (!Files.isRegularFile(questionsPath)) {
            throw new IllegalStateException("Required questions.csv is missing.");
        }

        List<Question> questions = readQuestions(questionsPath);
        List<Path> inputDocuments;
        try (var paths = Files.list(inputDirectory)) {
            inputDocuments = paths
                    .filter(path -> path.getFileName().toString().endsWith(".txt"))
                    .sorted()
                    .toList();
        }
        if (inputDocuments.size() != 4) {
            throw new IllegalStateException("Expected exactly four .txt evaluation documents.");
        }
        validateQuestionDocuments(questions, inputDocuments);

        LocalDate runDate = LocalDate.now();
        LocalDateTime runTimestamp = LocalDateTime.now();
        String gitCommit = readGitCommit(repositoryRoot);
        UUID evalUserId = null;
        List<Document> evalDocuments = new ArrayList<>();
        List<EvaluationRow> disabledRetryRows = List.of();
        List<EvaluationRow> enabledRetryRows = List.of();
        List<EndToEndRow> endToEndRows = List.of();
        Map<String, Integer> chunksPerDocument = Map.of();
        long plannedGroqCalls = 0;
        long actualGroqCalls = 0;
        String retryRunStatus = "completed";
        String cleanupFailure = null;
        Exception evaluationFailure = null;

        UserRepository userRepository = context.getBean(UserRepository.class);
        DocumentRepository documentRepository = context.getBean(DocumentRepository.class);
        VectorStoreService vectorStoreService = context.getBean(VectorStoreService.class);
        DocumentIngestionService ingestionService = context.getBean(DocumentIngestionService.class);
        LlmService llmService = context.getBean(LlmService.class);
        RagProperties ragProperties = context.getBean(RagProperties.class);
        GroqProperties groqProperties = context.getBean(GroqProperties.class);
        UpstashVectorProperties vectorProperties = context.getBean(UpstashVectorProperties.class);
        StringRedisTemplate stringRedisTemplate = context.getBean(StringRedisTemplate.class);
        boolean groqEnabled = context.getEnvironment()
                .getProperty("evaluation.groq-enabled", Boolean.class, true);
        boolean planOnly = context.getEnvironment()
                .getProperty("evaluation.plan-only", Boolean.class, false);
        boolean retryEnabled = Boolean.TRUE.equals(ragProperties.retryEnabled());

        if (vectorProperties.url() == null || vectorProperties.url().isBlank()
                || vectorProperties.token() == null || vectorProperties.token().isBlank()) {
            throw new IllegalStateException("Upstash Vector configuration is required.");
        }

        try {
            User evalUser = userRepository.save(User.builder()
                    .username("retrieval-eval-" + UUID.randomUUID())
                    .email("retrieval-eval-" + UUID.randomUUID() + "@invalid.local")
                    .build());
            evalUserId = evalUser.getId();

            for (Path documentPath : inputDocuments) {
                Document document = documentRepository.save(Document.builder()
                        .user(evalUser)
                        .fileName(documentPath.getFileName().toString())
                        .contentType("text/plain")
                        .status(DocumentStatus.PENDING)
                        .build());
                evalDocuments.add(document);
                ingestionService.processDocumentAsync(
                        document.getId(),
                        evalUserId,
                        Files.readAllBytes(documentPath),
                        document.getFileName());
            }

            waitForIngestion(documentRepository, evalDocuments);
            chunksPerDocument = evalDocuments.stream()
                    .collect(Collectors.toMap(
                            Document::getFileName,
                            document -> documentRepository.findById(document.getId())
                                    .orElseThrow(() -> new IllegalStateException(
                                            "An evaluation document row disappeared."))
                                    .getChunkCount(),
                            (first, second) -> first,
                            java.util.TreeMap::new));
            waitForSearchableVectors(vectorStoreService, evalUserId, evalDocuments);

            Map<String, ObservedQuestion> initialObservations = observeQuestions(
                    questions, evalUserId, vectorStoreService);
            disabledRetryRows = toEvaluationRows(
                    questions, initialObservations, initialObservations, false);

            List<Question> answerCheckQuestions = answerCheckQuestions(questions);
            List<Question> supplementalQuestions = answerCheckQuestions.stream()
                    .filter(question -> !initialObservations.containsKey(question.id()))
                    .toList();
            Map<String, ObservedQuestion> answerObservations = new HashMap<>(initialObservations);
            answerObservations.putAll(observeQuestions(
                    supplementalQuestions, evalUserId, vectorStoreService));
            List<EndToEndCase> endToEndCases = selectAnswerCheckCases(
                    answerCheckQuestions, answerObservations, ragProperties);
            plannedGroqCalls = groqEnabled && retryEnabled ? initialObservations.values().stream()
                    .filter(observation -> observation.error() == null)
                    .filter(observation -> filter(observation.rawResults(),
                            ragProperties.similarityThreshold(),
                            ragProperties.relativeScoreCutoff(),
                            true).isEmpty())
                    .count() : 0;
            long plannedTokenReservation = groqEnabled && retryEnabled ? initialObservations.values().stream()
                    .filter(observation -> observation.error() == null)
                    .filter(observation -> filter(observation.rawResults(),
                            ragProperties.similarityThreshold(),
                            ragProperties.relativeScoreCutoff(),
                            true).isEmpty())
                    .mapToLong(observation -> estimateReservedTokens(observation.question().question()))
                    .sum() : 0;
            long endToEndReservedTokens = groqEnabled ? endToEndCases.stream()
                    .filter(evaluationCase -> !evaluationCase.context().isEmpty())
                    .mapToLong(evaluationCase -> 2 * estimateAnswerTokens(
                            evaluationCase, groqProperties.chatMaxTokens()))
                    .sum() : 0;
            long plannedEndToEndCalls = groqEnabled ? endToEndCases.stream()
                    .filter(evaluationCase -> !evaluationCase.context().isEmpty())
                    .count() : 0;
            long possibleBlankAnswerRetries = plannedEndToEndCalls;
            long totalPlannedGroqCalls = plannedGroqCalls + plannedEndToEndCalls;
            long maximumPlannedGroqCalls = totalPlannedGroqCalls + possibleBlankAnswerRetries;
            long totalReservedTokens = plannedTokenReservation + endToEndReservedTokens;

            System.out.printf("Groq calls planned before execution: retry rephrases=%d, answer calls=%d, "
                            + "possible blank-answer retries=%d, maximum total=%d.%n",
                    plannedGroqCalls, plannedEndToEndCalls, possibleBlankAnswerRetries, maximumPlannedGroqCalls);
            System.out.println("Answer-check question IDs: "
                    + endToEndCases.stream().map(evaluationCase -> evaluationCase.question().id())
                            .collect(Collectors.joining(", ")));
            System.out.println("Groq answer question IDs planned: "
                    + endToEndCases.stream()
                            .filter(evaluationCase -> !evaluationCase.context().isEmpty())
                            .map(evaluationCase -> evaluationCase.question().id())
                            .collect(Collectors.joining(", ")));
            System.out.printf("Reserved token budget: %d total tokens; pacing limit: %d tokens/minute.%n",
                    totalReservedTokens, GROQ_TOKENS_PER_MINUTE);

            if (planOnly) {
                retryRunStatus = "plan only (no Groq calls sent)";
            } else if (!groqEnabled) {
                retryRunStatus = "skipped (evaluation.groq-enabled=false)";
            } else if (totalPlannedGroqCalls > 0
                    && (groqProperties.apiKey() == null || groqProperties.apiKey().isBlank())) {
                retryRunStatus = "unavailable: Groq API key is not configured";
                enabledRetryRows = rowsWithoutGroq(initialObservations, ragProperties);
            } else {
                TokenPacer tokenPacer = new TokenPacer(GROQ_TOKENS_PER_MINUTE);
                if (retryEnabled) {
                    RetryRun retryRun = runWithRetry(
                            questions, evalUserId, vectorStoreService, llmService, ragProperties, tokenPacer);
                    enabledRetryRows = retryRun.rows();
                    actualGroqCalls = retryRun.groqCalls();
                } else {
                    retryRunStatus = "disabled (rag.retry-enabled=false)";
                }
                EndToEndRun endToEndRun = runEndToEnd(
                        endToEndCases, llmService, tokenPacer, groqProperties);
                endToEndRows = endToEndRun.rows();
                actualGroqCalls += endToEndRun.groqCalls();
            }

            String csvFileName = "not written (plan-only)";
            if (!planOnly) {
                Path outputDirectory = repositoryRoot.resolve(Path.of("docs", "eval"));
                Files.createDirectories(outputDirectory);
                Path csvPath = outputDirectory.resolve(
                        "retrieval-evaluation-" + runTimestamp.format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
                                + "-" + gitCommit.substring(0, 12) + "-answer-check.csv");
                if (Files.exists(csvPath)) {
                    throw new IllegalStateException("The dated answer-check CSV already exists.");
                }
                writeCsv(
                        csvPath,
                        runDate,
                        gitCommit,
                        questions,
                        disabledRetryRows,
                        enabledRetryRows,
                        endToEndRows,
                        chunksPerDocument,
                        initialObservations,
                        plannedGroqCalls,
                        actualGroqCalls,
                        totalPlannedGroqCalls,
                        totalReservedTokens,
                        ragProperties);
                csvFileName = csvPath.getFileName().toString();
            }

            printReport(
                    runDate,
                    gitCommit,
                    questions,
                    disabledRetryRows,
                    enabledRetryRows,
                    endToEndRows,
                    chunksPerDocument,
                    initialObservations,
                    plannedGroqCalls,
                    actualGroqCalls,
                    plannedEndToEndCalls,
                    totalPlannedGroqCalls,
                    possibleBlankAnswerRetries,
                    maximumPlannedGroqCalls,
                    retryRunStatus,
                    ragProperties,
                    csvFileName);
        } catch (Exception e) {
            evaluationFailure = e;
        } finally {
            if (evalUserId != null) {
                try {
                    cleanup(evalUserId, evalDocuments, vectorStoreService, documentRepository, userRepository);
                } catch (Exception e) {
                    cleanupFailure = e.getClass().getSimpleName();
                } finally {
                    try {
                        String counterKey = "rl:chat:" + evalUserId;
                        stringRedisTemplate.delete(counterKey);
                        if (Boolean.TRUE.equals(stringRedisTemplate.hasKey(counterKey))) {
                            cleanupFailure = "EvaluationRateLimitKeyRemains";
                        }
                    } catch (Exception e) {
                        cleanupFailure = "EvaluationRateLimitKeyCleanupFailed";
                    }
                }
            }
        }

        if (cleanupFailure != null) {
            System.err.println("Evaluation cleanup failed (" + cleanupFailure
                    + "); eval database rows were retained where needed for cleanup.");
        } else if (evaluationFailure == null) {
            System.out.println("Cleanup verified: eval vectors, database rows, and Redis rate-limit key deleted.");
        }
        if (evaluationFailure != null) {
            throw evaluationFailure;
        }
        if (cleanupFailure != null) {
            throw new IllegalStateException("Evaluation cleanup was incomplete.");
        }
    }

    private List<Question> readQuestions(Path path) throws IOException {
        List<List<String>> rows = parseCsv(Files.readString(path, StandardCharsets.UTF_8));
        if (rows.isEmpty()) {
            throw new IllegalStateException("Questions CSV is empty.");
        }
        List<String> header = rows.getFirst();
        List<String> required = List.of("id", "question", "expected_phrase", "document", "type", "account", "note");
        if (!header.containsAll(required)) {
            throw new IllegalStateException("Questions CSV is missing required columns.");
        }
        Map<String, Integer> columnIndex = new HashMap<>();
        for (int i = 0; i < header.size(); i++) {
            columnIndex.put(header.get(i), i);
        }

        List<Question> questions = new ArrayList<>();
        for (int rowIndex = 1; rowIndex < rows.size(); rowIndex++) {
            List<String> row = rows.get(rowIndex);
            if (row.size() != header.size()) {
                throw new IllegalStateException("Questions CSV has a row with an unexpected column count.");
            }
            Question question = new Question(
                    field(row, columnIndex, "id"),
                    field(row, columnIndex, "question"),
                    field(row, columnIndex, "expected_phrase"),
                    field(row, columnIndex, "document"),
                    field(row, columnIndex, "type"),
                    field(row, columnIndex, "account"),
                    field(row, columnIndex, "note"));
            if (!"relevant".equals(question.type()) && !"off_topic".equals(question.type())) {
                throw new IllegalStateException("Questions CSV contains an unknown question type.");
            }
            questions.add(question);
        }
        if (questions.isEmpty()) {
            throw new IllegalStateException("Questions CSV contains no questions.");
        }
        return List.copyOf(questions);
    }

    private List<List<String>> parseCsv(String text) {
        List<List<String>> rows = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < text.length(); i++) {
            char current = text.charAt(i);
            if (quoted) {
                if (current == '"' && i + 1 < text.length() && text.charAt(i + 1) == '"') {
                    field.append('"');
                    i++;
                } else if (current == '"') {
                    quoted = false;
                } else {
                    field.append(current);
                }
            } else if (current == '"' && field.isEmpty()) {
                quoted = true;
            } else if (current == ',') {
                row.add(field.toString());
                field.setLength(0);
            } else if (current == '\n' || current == '\r') {
                if (current == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n') {
                    i++;
                }
                row.add(field.toString());
                field.setLength(0);
                if (!(row.size() == 1 && row.getFirst().isEmpty())) {
                    rows.add(row);
                }
                row = new ArrayList<>();
            } else {
                field.append(current);
            }
        }
        if (quoted) {
            throw new IllegalStateException("Questions CSV contains an unterminated quoted field.");
        }
        if (!row.isEmpty() || !field.isEmpty()) {
            row.add(field.toString());
            rows.add(row);
        }
        return rows;
    }

    private String field(List<String> row, Map<String, Integer> columns, String name) {
        return row.get(columns.get(name));
    }

    private void validateQuestionDocuments(List<Question> questions, List<Path> documents) {
        var knownDocuments = documents.stream()
                .map(path -> path.getFileName().toString())
                .collect(Collectors.toSet());
        for (Question question : questions) {
            if ("relevant".equals(question.type())
                    && (!knownDocuments.contains(question.document())
                    || question.expectedPhrase().isBlank())) {
                throw new IllegalStateException("A relevant question references a missing document or phrase.");
            }
        }
    }

    private void waitForIngestion(DocumentRepository repository, List<Document> documents)
            throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(DOCUMENT_READY_TIMEOUT_SECONDS).toNanos();
        while (System.nanoTime() < deadline) {
            boolean allReady = true;
            for (Document document : documents) {
                Document current = repository.findById(document.getId())
                        .orElseThrow(() -> new IllegalStateException("An evaluation document row disappeared."));
                if (current.getStatus() == DocumentStatus.FAILED) {
                    throw new IllegalStateException("A supplied document failed ingestion.");
                }
                if (current.getStatus() != DocumentStatus.READY) {
                    allReady = false;
                }
            }
            if (allReady) {
                return;
            }
            Thread.sleep(500);
        }
        throw new IllegalStateException("Document ingestion did not finish before timeout.");
    }

    private void waitForSearchableVectors(
            VectorStoreService vectorStoreService, UUID evalUserId, List<Document> documents)
            throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(DOCUMENT_READY_TIMEOUT_SECONDS).toNanos();
        while (System.nanoTime() < deadline) {
            boolean allSearchable = true;
            for (Document document : documents) {
                List<RetrievedChunk> matches = vectorStoreService.retrieveRaw(
                        evalUserId, "evaluation indexing readiness check", document.getId());
                if (matches.isEmpty()) {
                    allSearchable = false;
                }
            }
            if (allSearchable) {
                return;
            }
            Thread.sleep(1_000);
        }
        throw new IllegalStateException("Ingested vectors did not become searchable before timeout.");
    }

    private Map<String, ObservedQuestion> observeQuestions(
            List<Question> questions, UUID userId, VectorStoreService vectorStoreService) {
        Map<String, ObservedQuestion> results = new HashMap<>();
        for (Question question : questions) {
            long start = System.nanoTime();
            try {
                List<RetrievedChunk> rawResults = vectorStoreService.retrieveRaw(userId, question.question(), null);
                results.put(question.id(), new ObservedQuestion(
                        question, rawResults, System.nanoTime() - start, null));
            } catch (Exception e) {
                results.put(question.id(), new ObservedQuestion(
                        question, List.of(), System.nanoTime() - start, e.getClass().getSimpleName()));
            }
        }
        return results;
    }

    private List<Question> answerCheckQuestions(List<Question> questions) {
        Map<String, Question> byId = questions.stream()
                .collect(Collectors.toMap(Question::id, question -> question));
        List<Question> selected = new ArrayList<>();
        for (String id : ANSWER_CHECK_OFF_TOPIC_IDS) {
            Question question = byId.get(id);
            if (question == null || !"off_topic".equals(question.type())) {
                throw new IllegalStateException("A requested off-topic answer-check question is missing.");
            }
            selected.add(question);
        }
        selected.addAll(HELD_OUT_OFF_TOPIC);
        for (String id : ANSWER_CHECK_RELEVANT_IDS) {
            Question question = byId.get(id);
            if (question == null || !"relevant".equals(question.type())) {
                throw new IllegalStateException("A requested relevant answer-check question is missing.");
            }
            selected.add(question);
        }
        return List.copyOf(selected);
    }

    private List<EndToEndCase> selectAnswerCheckCases(
            List<Question> questions,
            Map<String, ObservedQuestion> observations,
            RagProperties ragProperties) {
        List<EndToEndCase> cases = new ArrayList<>();
        for (Question question : questions) {
            ObservedQuestion observation = observations.get(question.id());
            List<RetrievedChunk> rawResults = observation == null
                    ? List.of() : observation.rawResults();
            List<RetrievedChunk> accepted = filter(
                    rawResults,
                    ragProperties.similarityThreshold(),
                    ragProperties.relativeScoreCutoff(),
                    true);
            RetrievedChunk top = rawResults.isEmpty() ? null : rawResults.getFirst();
            cases.add(new EndToEndCase(
                    question,
                    top == null ? null : top.similarity(),
                    top == null ? null : top.fileName(),
                    accepted));
        }
        return List.copyOf(cases);
    }

    private EndToEndRun runEndToEnd(
            List<EndToEndCase> cases,
            LlmService llmService,
            TokenPacer tokenPacer,
            GroqProperties groqProperties) {
        List<EndToEndRow> rows = new ArrayList<>();
        long groqCalls = 0;
        for (EndToEndCase evaluationCase : cases) {
            long start = System.nanoTime();
            AtomicInteger questionGroqCalls = new AtomicInteger();
            Runnable beforeGroqCall = () -> {
                try {
                    tokenPacer.reserve(estimateAnswerTokens(
                            evaluationCase, groqProperties.chatMaxTokens()));
                    questionGroqCalls.incrementAndGet();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Evaluation token pacing was interrupted.", e);
                }
            };
            try {
                String answer;
                if (evaluationCase.context().isEmpty()) {
                    answer = PromptTemplates.REFUSAL_REPLY;
                } else {
                    answer = streamEvalAnswer(evaluationCase, llmService, groqProperties, beforeGroqCall);
                    if (answer.isBlank()) {
                        answer = streamEvalAnswer(evaluationCase, llmService, groqProperties, beforeGroqCall);
                        if (answer.isBlank()) {
                            throw new IllegalStateException("AI service returned an empty answer after retry.");
                        }
                    }
                }
                boolean refused = PromptTemplates.REFUSAL_REPLY.equals(answer.trim());
                rows.add(new EndToEndRow(
                        evaluationCase.question(),
                        evaluationCase.topScore(),
                        evaluationCase.topDocument(),
                        refused,
                        answer,
                        System.nanoTime() - start,
                        null));
            } catch (Exception e) {
                rows.add(new EndToEndRow(
                        evaluationCase.question(),
                        evaluationCase.topScore(),
                        evaluationCase.topDocument(),
                        false,
                        "",
                        System.nanoTime() - start,
                        e.getClass().getSimpleName()));
            } finally {
                groqCalls += questionGroqCalls.get();
            }
        }
        return new EndToEndRun(List.copyOf(rows), groqCalls);
    }

    private String streamEvalAnswer(
            EndToEndCase evaluationCase,
            LlmService llmService,
            GroqProperties groqProperties,
            Runnable beforeGroqCall) {
        beforeGroqCall.run();
        List<GroqRequest.Message> messages = PromptTemplates.buildChatMessages(
                List.of(), evaluationCase.question().question(), evaluationCase.context(), null);
        List<String> tokens = Flux.defer(() -> llmService.stream(
                        messages,
                        groqProperties.model(),
                        groqProperties.chatMaxTokens(),
                        groqProperties.chatReasoningEffort(),
                        "ai"))
                .collectList()
                .block();
        return tokens == null ? "" : String.join("", tokens);
    }

    private long estimateAnswerTokens(EndToEndCase evaluationCase, int maxTokens) {
        String context = PromptTemplates.buildRagSystemPrompt(evaluationCase.context());
        String userPrompt = evaluationCase.question().question();
        return context.getBytes(StandardCharsets.UTF_8).length
                + userPrompt.getBytes(StandardCharsets.UTF_8).length
                + 1024
                + maxTokens;
    }

    private RetryRun runWithRetry(
            List<Question> questions,
            UUID userId,
            VectorStoreService vectorStoreService,
            LlmService llmService,
            RagProperties ragProperties,
            TokenPacer tokenPacer) throws InterruptedException {
        List<EvaluationRow> rows = new ArrayList<>();
        long groqCalls = 0;

        for (Question question : questions) {
            List<RetrievedChunk> initialResults;
            long start = System.nanoTime();
            try {
                initialResults = vectorStoreService.retrieveRaw(userId, question.question(), null);
            } catch (Exception e) {
                rows.add(new EvaluationRow(question, List.of(), List.of(), true,
                        false, System.nanoTime() - start, e.getClass().getSimpleName()));
                continue;
            }
            long initialLatency = System.nanoTime() - start;
            List<RetrievedChunk> acceptedInitial = filter(
                    initialResults,
                    ragProperties.similarityThreshold(),
                    ragProperties.relativeScoreCutoff(),
                    true);
            if (!acceptedInitial.isEmpty()) {
                rows.add(new EvaluationRow(question, initialResults, initialResults, true, false,
                        initialLatency, null));
                continue;
            }
            try {
                tokenPacer.reserve(estimateReservedTokens(question.question()));
                groqCalls++;
                String rephrased = llmService.rephraseForEvaluation(
                        question.question(), EVALUATION_REPHRASE_MAX_TOKENS);
                List<RetrievedChunk> postRetryResults =
                        vectorStoreService.retrieveRaw(userId, rephrased, null);
                rows.add(new EvaluationRow(question, initialResults, postRetryResults, true, true,
                        initialLatency, null));
            } catch (Exception e) {
                rows.add(new EvaluationRow(question, initialResults, List.of(), true, true,
                        initialLatency, e.getClass().getSimpleName()));
            }
        }
        return new RetryRun(List.copyOf(rows), groqCalls);
    }

    private List<EvaluationRow> toEvaluationRows(
            List<Question> questions,
            Map<String, ObservedQuestion> observations,
            Map<String, ObservedQuestion> finalObservations,
            boolean retryEnabledRun) {
        return questions.stream()
                .map(question -> {
                    ObservedQuestion initial = observations.get(question.id());
                    ObservedQuestion finalResult = finalObservations.get(question.id());
                    return new EvaluationRow(
                            question,
                            initial.rawResults(),
                            finalResult.rawResults(),
                            retryEnabledRun,
                            false,
                            initial.latencyNanos(),
                            finalResult.error());
                })
                .toList();
    }

    private List<RetrievedChunk> filter(
            List<RetrievedChunk> rawResults, double threshold, double relativeCutoff, boolean cutoffEnabled) {
        List<RetrievedChunk> thresholdMatches = rawResults.stream()
                .filter(chunk -> chunk.content() != null && chunk.similarity() >= threshold)
                .toList();
        if (!cutoffEnabled || thresholdMatches.size() <= 1) {
            return thresholdMatches;
        }
        double topScore = thresholdMatches.getFirst().similarity();
        return thresholdMatches.stream()
                .filter(chunk -> chunk.similarity() >= topScore - relativeCutoff)
                .toList();
    }

    private QuestionMetrics metrics(
            List<Question> questions,
            Map<String, List<RetrievedChunk>> results,
            Map<String, String> errors,
            double threshold,
            double relativeCutoff,
            boolean cutoffEnabled) {
        List<Question> relevant = questions.stream().filter(q -> "relevant".equals(q.type())).toList();
        List<Question> offTopic = questions.stream().filter(q -> "off_topic".equals(q.type())).toList();
        int[] hits = new int[3];
        int relevantBlocked = 0;
        int offTopicBlocked = 0;
        Rational reciprocalRankSum = Rational.ZERO;

        for (Question question : relevant) {
            List<RetrievedChunk> chunks = filter(
                    results.getOrDefault(question.id(), List.of()), threshold, relativeCutoff, cutoffEnabled);
            if (errors.containsKey(question.id()) || chunks.isEmpty()) {
                relevantBlocked++;
            }
            int rank = matchingRank(question, chunks);
            if (rank > 0) {
                if (rank <= 1) hits[0]++;
                if (rank <= 3) hits[1]++;
                if (rank <= 5) hits[2]++;
                reciprocalRankSum = reciprocalRankSum.add(new Rational(BigInteger.ONE, BigInteger.valueOf(rank)));
            }
        }
        for (Question question : offTopic) {
            List<RetrievedChunk> chunks = filter(
                    results.getOrDefault(question.id(), List.of()), threshold, relativeCutoff, cutoffEnabled);
            if (errors.containsKey(question.id()) || chunks.isEmpty()) {
                offTopicBlocked++;
            }
        }

        return new QuestionMetrics(
                relevant.size(),
                offTopic.size(),
                hits[0],
                hits[1],
                hits[2],
                relevantBlocked,
                offTopicBlocked,
                reciprocalRankSum.divide(Math.max(1, relevant.size())));
    }

    private int matchingRank(Question question, List<RetrievedChunk> chunks) {
        String expected = question.expectedPhrase().toLowerCase(Locale.ROOT);
        for (int index = 0; index < Math.min(5, chunks.size()); index++) {
            RetrievedChunk chunk = chunks.get(index);
            if (question.document().equals(chunk.fileName())
                    && chunk.content().toLowerCase(Locale.ROOT).contains(expected)) {
                return index + 1;
            }
        }
        return 0;
    }

    private Map<String, List<RetrievedChunk>> resultsMap(List<EvaluationRow> rows) {
        return rows.stream().collect(Collectors.toMap(
                row -> row.question().id(),
                EvaluationRow::finalResults,
                (first, ignored) -> first));
    }

    private Map<String, String> errorsMap(List<EvaluationRow> rows) {
        return rows.stream()
                .filter(row -> row.error() != null)
                .collect(Collectors.toMap(
                        row -> row.question().id(),
                        EvaluationRow::error,
                        (first, ignored) -> first));
    }

    private List<RetrievedChunk> rawResultsFor(
            Question question, Map<String, ObservedQuestion> observations) {
        ObservedQuestion observation = observations.get(question.id());
        return observation == null ? List.of() : observation.rawResults();
    }

    private List<Long> latencies(Map<String, ObservedQuestion> observations) {
        return observations.values().stream()
                .map(ObservedQuestion::latencyNanos)
                .sorted()
                .toList();
    }

    private Long percentile(List<Long> sortedLatencies, int percentile) {
        if (sortedLatencies.isEmpty()) {
            return null;
        }
        int rank = (percentile * sortedLatencies.size() + 99) / 100;
        return sortedLatencies.get(Math.max(0, rank - 1));
    }

    private void printReport(
            LocalDate runDate,
            String gitCommit,
            List<Question> questions,
            List<EvaluationRow> disabledRetryRows,
            List<EvaluationRow> enabledRetryRows,
            List<EndToEndRow> endToEndRows,
            Map<String, Integer> chunksPerDocument,
            Map<String, ObservedQuestion> initialObservations,
            long plannedGroqCalls,
            long actualGroqCalls,
            long plannedEndToEndCalls,
            long totalPlannedGroqCalls,
            long possibleBlankAnswerRetries,
            long maximumPlannedGroqCalls,
            String retryRunStatus,
            RagProperties ragProperties,
            String csvFileName) throws IOException {
        Map<String, List<RetrievedChunk>> disabledResults = resultsMap(disabledRetryRows);
        Map<String, String> disabledErrors = errorsMap(disabledRetryRows);
        Map<String, List<RetrievedChunk>> enabledResults = resultsMap(enabledRetryRows);
        Map<String, String> enabledErrors = errorsMap(enabledRetryRows);

        QuestionMetrics disabledMetrics = metrics(
                questions, disabledResults, disabledErrors, ragProperties.similarityThreshold(),
                ragProperties.relativeScoreCutoff(), true);
        QuestionMetrics enabledMetrics = metrics(
                questions, enabledResults, enabledErrors, ragProperties.similarityThreshold(),
                ragProperties.relativeScoreCutoff(), true);

        System.out.println();
        System.out.println("Retrieval evaluation results");
        System.out.println("Date: " + runDate + " | Git commit: " + gitCommit);
        System.out.println("Questions: " + questions.size()
                + " (" + disabledMetrics.relevantCount() + " relevant, "
                + disabledMetrics.offTopicCount() + " off_topic)");
        System.out.println();
        System.out.println("| Retry | Hit@1 | Hit@3 | Hit@5 | MRR | Relevant blocked | Off-topic blocked |");
        System.out.println("| --- | ---: | ---: | ---: | ---: | ---: | ---: |");
        printMetricRow("false", disabledMetrics);
        if (enabledRetryRows.isEmpty()) {
            System.out.println("| not run | - | - | - | - | - | - |");
        } else {
            printMetricRow("true", enabledMetrics);
        }
        System.out.printf("Chunk settings: size=%d, overlap=%d.%n",
                ragProperties.chunkSize(), ragProperties.chunkOverlap());
        System.out.println("Chunks per document:");
        chunksPerDocument.forEach((name, count) -> System.out.printf("| %s | %d |%n", name, count));
        System.out.printf("Lowest relevant top score: %s.%n",
                extremeTopScore(questions, initialObservations, "relevant", true));
        System.out.printf("Highest off-topic top score: %s.%n",
                extremeTopScore(questions, initialObservations, "off_topic", false));
        System.out.println();
        System.out.printf("Groq calls planned before execution: retry=%d, answer calls=%d, "
                        + "possible blank-answer retries=%d, maximum total=%d.%n",
                plannedGroqCalls, plannedEndToEndCalls, possibleBlankAnswerRetries, maximumPlannedGroqCalls);
        System.out.printf("Groq calls attempted: %d.%n", actualGroqCalls);
        System.out.println("Retry run status: " + retryRunStatus + ".");
        System.out.printf("Relevant questions rescued by retry: %s.%n",
                questionIds(rescuedRelevantQuestions(
                        questions, disabledRetryRows, enabledRetryRows, ragProperties)));
        System.out.printf("Off-topic questions let through by retry: %s.%n",
                questionIds(wronglyAllowedQuestions(questions, disabledRetryRows, enabledRetryRows, ragProperties)));
        System.out.printf("Retrieval latency (nearest-rank; dense gate plus hybrid reranking): "
                        + "p50=%s ms, p95=%s ms.%n",
                nanosToMillis(percentile(latencies(initialObservations), 50)),
                nanosToMillis(percentile(latencies(initialObservations), 95)));

        System.out.println();
        System.out.println("Answer checks (real chat service; Groq when context passes the retrieval filters)");
        System.out.println("| ID | Type | Top score | Exact fixed refusal? | Status |");
        System.out.println("| --- | --- | ---: | --- | --- |");
        for (EndToEndRow row : endToEndRows) {
            System.out.printf("| %s | %s | %s | %s | %s |%n",
                    row.question().id(),
                    row.question().type(),
                    row.topScore() == null ? "none" : Double.toString(row.topScore()),
                    row.refused() ? "yes" : "no",
                    row.error() == null ? "ok" : row.error());
        }
        if (endToEndRows.isEmpty()) {
            System.out.println("No answer checks ran.");
        }
        System.out.printf("Exact fixed refusals: %d/%d.%n",
                endToEndRows.stream().filter(EndToEndRow::refused).count(), endToEndRows.size());
        long emptyAnswers = endToEndRows.stream()
                .filter(row -> row.answerText() == null || row.answerText().isBlank())
                .count();
        long answered = endToEndRows.stream()
                .filter(row -> !row.refused())
                .filter(row -> row.answerText() != null && !row.answerText().isBlank())
                .count();
        System.out.printf("Answered (non-refusal): %d/%d; empty: %d/%d.%n",
                answered, endToEndRows.size(), emptyAnswers, endToEndRows.size());

        System.out.println();
        System.out.println("Threshold sweep (relative cutoff enabled at " + ragProperties.relativeScoreCutoff() + ")");
        System.out.println("| Threshold | Relevant blocked | Off-topic blocked | Balanced accuracy |");
        System.out.println("| ---: | ---: | ---: | ---: |");
        List<ThresholdMetrics> thresholdMetrics = new ArrayList<>();
        for (double threshold : THRESHOLDS) {
            QuestionMetrics result = metricsFromObservations(
                    questions, initialObservations, threshold, ragProperties.relativeScoreCutoff(), true);
            Rational balancedAccuracy = result.relevantPassRate()
                    .add(result.offTopicBlockRate())
                    .divide(2);
            ThresholdMetrics entry = new ThresholdMetrics(threshold, result, balancedAccuracy);
            thresholdMetrics.add(entry);
            System.out.printf("| %s | %s | %s | %s |%n",
                    Double.toString(threshold),
                    result.relevantBlockedRate(),
                    result.offTopicBlockedRate(),
                    balancedAccuracy.percent());
        }
        ThresholdMetrics bestThreshold = thresholdMetrics.stream()
                .max(Comparator.comparing(ThresholdMetrics::balancedAccuracy))
                .orElseThrow();
        System.out.printf("Best separating threshold by balanced accuracy: %s (%s).%n",
                Double.toString(bestThreshold.threshold()), bestThreshold.balancedAccuracy().percent());

        System.out.println();
        System.out.println("Relative cutoff comparison at configured threshold "
                + ragProperties.similarityThreshold() + " (cutoff=" + ragProperties.relativeScoreCutoff() + ")");
        System.out.println("| Relative cutoff | Relevant blocked | Off-topic blocked |");
        System.out.println("| --- | ---: | ---: |");
        for (boolean cutoffEnabled : List.of(false, true)) {
            QuestionMetrics result = metricsFromObservations(
                    questions, initialObservations, ragProperties.similarityThreshold(),
                    ragProperties.relativeScoreCutoff(), cutoffEnabled);
            System.out.printf("| %s | %s | %s |%n",
                    cutoffEnabled ? "on" : "off",
                    result.relevantBlockedRate(),
                    result.offTopicBlockedRate());
        }

        System.out.println();
        System.out.println("Off-topic top results (original question, before retry)");
        System.out.println("| ID | Question | Top score | Document |");
        System.out.println("| --- | --- | ---: | --- |");
        for (Question question : questions) {
            if (!"off_topic".equals(question.type())) {
                continue;
            }
            List<RetrievedChunk> raw = rawResultsFor(question, initialObservations);
            RetrievedChunk top = raw.isEmpty() ? null : raw.getFirst();
            System.out.printf("| %s | %s | %s | %s |%n",
                    question.id(),
                    markdownCell(question.question()),
                    top == null ? "none" : Double.toString(top.similarity()),
                    top == null ? "none" : markdownCell(top.fileName()));
        }

        printFailures(disabledRetryRows, enabledRetryRows);
        System.out.println();
        System.out.println("CSV: docs/eval/" + csvFileName);
    }

    private QuestionMetrics metricsFromObservations(
            List<Question> questions,
            Map<String, ObservedQuestion> observations,
            double threshold,
            double relativeCutoff,
            boolean cutoffEnabled) {
        Map<String, List<RetrievedChunk>> raw = observations.values().stream()
                .collect(Collectors.toMap(
                        observation -> observation.question().id(),
                        ObservedQuestion::rawResults));
        Map<String, String> errors = observations.values().stream()
                .filter(observation -> observation.error() != null)
                .collect(Collectors.toMap(
                        observation -> observation.question().id(),
                        ObservedQuestion::error));
        return metrics(questions, raw, errors, threshold, relativeCutoff, cutoffEnabled);
    }

    private List<Question> rescuedRelevantQuestions(
            List<Question> questions,
            List<EvaluationRow> disabledRows,
            List<EvaluationRow> enabledRows,
            RagProperties ragProperties) {
        Map<String, EvaluationRow> disabled = disabledRows.stream()
                .collect(Collectors.toMap(row -> row.question().id(), row -> row));
        Map<String, EvaluationRow> enabled = enabledRows.stream()
                .collect(Collectors.toMap(row -> row.question().id(), row -> row));
        return questions.stream()
                .filter(question -> "relevant".equals(question.type()))
                .filter(question -> {
                    EvaluationRow before = disabled.get(question.id());
                    EvaluationRow after = enabled.get(question.id());
                    return before != null && after != null
                            && before.error() == null && after.error() == null
                    && after.retryAttempted()
                    && filter(before.finalResults(), ragProperties.similarityThreshold(),
                            ragProperties.relativeScoreCutoff(), true).isEmpty()
                    && matchingRank(question, filter(after.finalResults(),
                            ragProperties.similarityThreshold(),
                            ragProperties.relativeScoreCutoff(), true)) > 0;
                })
                .toList();
    }

    private List<Question> wronglyAllowedQuestions(
            List<Question> questions,
            List<EvaluationRow> disabledRows,
            List<EvaluationRow> enabledRows,
            RagProperties ragProperties) {
        Map<String, EvaluationRow> disabled = disabledRows.stream()
                .collect(Collectors.toMap(row -> row.question().id(), row -> row));
        Map<String, EvaluationRow> enabled = enabledRows.stream()
                .collect(Collectors.toMap(row -> row.question().id(), row -> row));
        return questions.stream()
                .filter(question -> "off_topic".equals(question.type()))
                .filter(question -> {
                    EvaluationRow before = disabled.get(question.id());
                    EvaluationRow after = enabled.get(question.id());
                    return before != null && after != null
                            && filter(before.finalResults(), ragProperties.similarityThreshold(),
                                    ragProperties.relativeScoreCutoff(), true).isEmpty()
                            && after.retryAttempted()
                            && after.error() == null
                            && !filter(after.finalResults(), ragProperties.similarityThreshold(),
                                    ragProperties.relativeScoreCutoff(), true).isEmpty();
                })
                .toList();
    }

    private String questionIds(List<Question> questions) {
        return questions.isEmpty() ? "0" : questions.stream().map(Question::id).collect(Collectors.joining(", "));
    }

    private void printMetricRow(String label, QuestionMetrics metrics) {
        System.out.printf("| %s | %s | %s | %s | %s | %s | %s |%n",
                label,
                metrics.hitRate(metrics.hitAt1()),
                metrics.hitRate(metrics.hitAt3()),
                metrics.hitRate(metrics.hitAt5()),
                metrics.meanReciprocalRank(),
                metrics.relevantBlockedRate(),
                metrics.offTopicBlockedRate());
    }

    private void printFailures(List<EvaluationRow> disabledRows, List<EvaluationRow> enabledRows) {
        List<EvaluationRow> failures = new ArrayList<>();
        disabledRows.stream().filter(row -> row.error() != null).forEach(failures::add);
        enabledRows.stream().filter(row -> row.error() != null).forEach(failures::add);

        System.out.println();
        System.out.println("Failed questions");
        if (failures.isEmpty()) {
            System.out.println("None (0 retrieval/retry failures).");
            return;
        }
        System.out.println("| Run | ID | Question | Error | Top results |");
        System.out.println("| --- | --- | --- | --- | --- |");
        for (EvaluationRow failure : failures) {
            System.out.printf("| %s | %s | %s | %s | %s |%n",
                    failure.retryEnabledRun() ? "retry-enabled" : "retry-disabled",
                    failure.question().id(),
                    markdownCell(failure.question().question()),
                    failure.error(),
                    markdownCell(resultSummary(failure.initialResults())));
        }
    }

    private String markdownCell(String value) {
        return value.replace("|", "\\|").replace("\r", " ").replace("\n", " ");
    }

    private String resultSummary(List<RetrievedChunk> chunks) {
        return chunks.stream()
                .limit(5)
                .map(chunk -> chunk.fileName() + "@" + Double.toString(chunk.similarity()))
                .collect(Collectors.joining("; "));
    }

    private String extremeTopScore(
            List<Question> questions,
            Map<String, ObservedQuestion> observations,
            String questionType,
            boolean minimum) {
        List<Double> scores = questions.stream()
                .filter(question -> questionType.equals(question.type()))
                .map(question -> observations.get(question.id()))
                .filter(observation -> observation != null
                        && observation.error() == null
                        && !observation.rawResults().isEmpty())
                .map(observation -> observation.rawResults().getFirst().similarity())
                .toList();
        if (scores.isEmpty()) {
            return "n/a";
        }
        return Double.toString(minimum
                ? scores.stream().mapToDouble(Double::doubleValue).min().orElseThrow()
                : scores.stream().mapToDouble(Double::doubleValue).max().orElseThrow());
    }

    private void writeCsv(
            Path path,
            LocalDate date,
            String gitCommit,
            List<Question> questions,
            List<EvaluationRow> disabledRows,
            List<EvaluationRow> enabledRows,
            List<EndToEndRow> endToEndRows,
            Map<String, Integer> chunksPerDocument,
            Map<String, ObservedQuestion> initialObservations,
            long plannedGroqCalls,
            long actualGroqCalls,
            long totalPlannedGroqCalls,
            long plannedTokenReservation,
            RagProperties ragProperties) throws IOException {
        List<String> header = List.of(
                "record_type", "date", "git_commit", "run", "question_id", "type",
                "question", "expected_phrase", "document", "account", "note", "status",
                "threshold", "relative_cutoff", "initial_top_score", "initial_top_document",
                "final_top_score", "final_top_document", "top_results", "blocked",
                "hit_at_1", "hit_at_3", "hit_at_5", "mrr_numerator", "mrr_denominator",
                "retry_used", "retry_rescued", "off_topic_wrongly_allowed", "latency_ns",
                "metric", "numerator", "denominator", "exact_value",
                "answer_refused", "groq_calls_planned_total", "answer_text");
        List<List<String>> rows = new ArrayList<>();
        rows.add(header);

        for (EvaluationRow evaluation : concat(disabledRows, enabledRows)) {
            Question question = evaluation.question();
            List<RetrievedChunk> finalChunks = filter(
                    evaluation.finalResults(), ragProperties.similarityThreshold(),
                    ragProperties.relativeScoreCutoff(), true);
            int rank = matchingRank(question, finalChunks);
            boolean blocked = evaluation.error() != null || finalChunks.isEmpty();
            boolean rescued = "relevant".equals(question.type())
                    && evaluation.retryAttempted()
                    && rank > 0
                    && filter(evaluation.initialResults(), ragProperties.similarityThreshold(),
                            ragProperties.relativeScoreCutoff(), true).isEmpty();
            boolean wronglyAllowed = "off_topic".equals(question.type())
                    && evaluation.retryAttempted()
                    && !blocked
                    && filter(evaluation.initialResults(), ragProperties.similarityThreshold(),
                            ragProperties.relativeScoreCutoff(), true).isEmpty();
            List<RetrievedChunk> initial = evaluation.initialResults();
            RetrievedChunk initialTop = initial.isEmpty() ? null : initial.getFirst();
            RetrievedChunk finalTop = evaluation.finalResults().isEmpty()
                    ? null : evaluation.finalResults().getFirst();
            rows.add(List.of(
                    "question",
                    date.toString(),
                    gitCommit,
                    evaluation.retryEnabledRun() ? "retry-enabled" : "retry-disabled",
                    question.id(),
                    question.type(),
                    question.question(),
                    question.expectedPhrase(),
                    question.document(),
                    question.account(),
                    question.note(),
                    evaluation.error() == null ? "ok" : "failed:" + evaluation.error(),
                    Double.toString(ragProperties.similarityThreshold()),
                    Double.toString(ragProperties.relativeScoreCutoff()),
                    initialTop == null ? "" : Double.toString(initialTop.similarity()),
                    initialTop == null ? "" : initialTop.fileName(),
                    finalTop == null ? "" : Double.toString(finalTop.similarity()),
                    finalTop == null ? "" : finalTop.fileName(),
                    resultSummary(evaluation.finalResults()),
                    Boolean.toString(blocked),
                    Boolean.toString(rank == 1),
                    Boolean.toString(rank > 0 && rank <= 3),
                    Boolean.toString(rank > 0 && rank <= 5),
                    rank == 0 ? "0" : Integer.toString(60 / rank),
                    "60",
                    Boolean.toString(evaluation.retryAttempted()),
                    Boolean.toString(rescued),
                    Boolean.toString(wronglyAllowed),
                    Long.toString(evaluation.latencyNanos()),
                    "",
                    "",
                    "",
                    "",
                    "",
                    "",
                    ""));
        }

        for (EndToEndRow evaluation : endToEndRows) {
            List<String> row = new ArrayList<>(java.util.Collections.nCopies(header.size(), ""));
            row.set(0, "end_to_end");
            row.set(1, date.toString());
            row.set(2, gitCommit);
            row.set(3, "real-chat");
            row.set(4, evaluation.question().id());
            row.set(5, evaluation.question().type());
            row.set(6, evaluation.question().question());
            row.set(11, evaluation.error() == null ? "ok" : "failed:" + evaluation.error());
            row.set(12, Double.toString(ragProperties.similarityThreshold()));
            row.set(13, Double.toString(ragProperties.relativeScoreCutoff()));
            if (evaluation.topScore() != null) {
                row.set(14, Double.toString(evaluation.topScore()));
            }
            if (evaluation.topDocument() != null) {
                row.set(15, evaluation.topDocument());
            }
            row.set(28, Long.toString(evaluation.latencyNanos()));
            row.set(33, Boolean.toString(evaluation.refused()));
            row.set(34, Long.toString(totalPlannedGroqCalls));
            row.set(35, evaluation.answerText());
            rows.add(row);
        }

        rows.add(metricCsvRow(date, gitCommit, "chunking", "", "chunk_size",
                ragProperties.chunkSize(), 1));
        rows.add(metricCsvRow(date, gitCommit, "chunking", "", "chunk_overlap",
                ragProperties.chunkOverlap(), 1));
        chunksPerDocument.forEach((name, count) -> rows.add(
                metricCsvRow(date, gitCommit, "chunking", "", "chunks_" + name, count, 1)));

        for (double threshold : THRESHOLDS) {
            QuestionMetrics result = metricsFromObservations(
                    questions, initialObservations, threshold, ragProperties.relativeScoreCutoff(), true);
            rows.add(metricCsvRow(date, gitCommit, "threshold-sweep", Double.toString(threshold),
                    "relevant_blocked", result.relevantBlocked(), result.relevantCount()));
            rows.add(metricCsvRow(date, gitCommit, "threshold-sweep", Double.toString(threshold),
                    "off_topic_blocked", result.offTopicBlocked(), result.offTopicCount()));
            Rational balanced = result.relevantPassRate().add(result.offTopicBlockRate()).divide(2);
            rows.add(metricCsvRow(date, gitCommit, "threshold-sweep", Double.toString(threshold),
                    "balanced_accuracy", balanced.numerator().longValueExact(),
                    balanced.denominator().longValueExact()));
        }

        for (boolean cutoffEnabled : List.of(false, true)) {
            QuestionMetrics result = metricsFromObservations(
                    questions, initialObservations, ragProperties.similarityThreshold(),
                    ragProperties.relativeScoreCutoff(), cutoffEnabled);
            String run = cutoffEnabled ? "relative-cutoff-on" : "relative-cutoff-off";
            rows.add(metricCsvRow(date, gitCommit, run, Double.toString(ragProperties.similarityThreshold()),
                    "relevant_blocked", result.relevantBlocked(), result.relevantCount()));
            rows.add(metricCsvRow(date, gitCommit, run, Double.toString(ragProperties.similarityThreshold()),
                    "off_topic_blocked", result.offTopicBlocked(), result.offTopicCount()));
        }

        QuestionMetrics disabledMetrics = metrics(
                questions, resultsMap(disabledRows), errorsMap(disabledRows),
                ragProperties.similarityThreshold(), ragProperties.relativeScoreCutoff(), true);
        List<Map.Entry<String, QuestionMetrics>> retryMetrics = new ArrayList<>();
        retryMetrics.add(Map.entry("retry-disabled", disabledMetrics));
        if (!enabledRows.isEmpty()) {
            retryMetrics.add(Map.entry("retry-enabled", metrics(
                    questions, resultsMap(enabledRows), errorsMap(enabledRows),
                    ragProperties.similarityThreshold(), ragProperties.relativeScoreCutoff(), true)));
        }
        for (var run : retryMetrics) {
            String runName = run.getKey();
            QuestionMetrics result = run.getValue();
            rows.add(metricCsvRow(date, gitCommit, runName, Double.toString(ragProperties.similarityThreshold()),
                    "hit_at_1", result.hitAt1(), result.relevantCount()));
            rows.add(metricCsvRow(date, gitCommit, runName, Double.toString(ragProperties.similarityThreshold()),
                    "hit_at_3", result.hitAt3(), result.relevantCount()));
            rows.add(metricCsvRow(date, gitCommit, runName, Double.toString(ragProperties.similarityThreshold()),
                    "hit_at_5", result.hitAt5(), result.relevantCount()));
            rows.add(metricCsvRow(date, gitCommit, runName, Double.toString(ragProperties.similarityThreshold()),
                    "relevant_blocked", result.relevantBlocked(), result.relevantCount()));
            rows.add(metricCsvRow(date, gitCommit, runName, Double.toString(ragProperties.similarityThreshold()),
                    "off_topic_blocked", result.offTopicBlocked(), result.offTopicCount()));
            rows.add(metricCsvRow(date, gitCommit, runName, Double.toString(ragProperties.similarityThreshold()),
                    "mrr", result.meanReciprocalRank().numerator().longValueExact(),
                    result.meanReciprocalRank().denominator().longValueExact()));
        }
        rows.add(metricCsvRow(date, gitCommit, "retry-evaluation", "",
                "groq_calls_planned", plannedGroqCalls, 1));
        rows.add(metricCsvRow(date, gitCommit, "retry-evaluation", "",
                "groq_calls_attempted", actualGroqCalls, 1));
        rows.add(metricCsvRow(date, gitCommit, "retry-evaluation", "",
                "reserved_tokens", plannedTokenReservation, 1));
        rows.add(metricCsvRow(date, gitCommit, "retry-evaluation", "",
                "retry_calls_planned", plannedGroqCalls, 1));
        rows.add(metricCsvRow(date, gitCommit, "retry-evaluation", "",
                "groq_calls_attempted_total", actualGroqCalls, 1));
        rows.add(metricCsvRow(date, gitCommit, "end-to-end", "",
                "end_to_end_calls_planned", endToEndRows.size(), 1));
        rows.add(metricCsvRow(date, gitCommit, "end-to-end", "",
                "exact_refusals", endToEndRows.stream().filter(EndToEndRow::refused).count(), 1));
        rows.add(metricCsvRow(date, gitCommit, "retry-evaluation", "",
                "relevant_questions_rescued", rescuedRelevantQuestions(
                        questions, disabledRows, enabledRows, ragProperties).size(), 1));
        rows.add(metricCsvRow(date, gitCommit, "retry-evaluation", "",
                "off_topic_questions_wrongly_allowed", wronglyAllowedQuestions(
                        questions, disabledRows, enabledRows, ragProperties).size(), 1));
        Long p50Nanos = percentile(latencies(initialObservations), 50);
        Long p95Nanos = percentile(latencies(initialObservations), 95);
        rows.add(metricCsvRow(date, gitCommit, "latency", "",
                "retrieval_p50_nanos", p50Nanos == null ? 0 : p50Nanos, p50Nanos == null ? 0 : 1));
        rows.add(metricCsvRow(date, gitCommit, "latency", "",
                "retrieval_p95_nanos", p95Nanos == null ? 0 : p95Nanos, p95Nanos == null ? 0 : 1));

        StringBuilder csv = new StringBuilder();
        for (List<String> row : rows) {
            csv.append(row.stream().map(this::csvCell).collect(Collectors.joining(","))).append("\r\n");
        }
        Files.writeString(path, csv, StandardCharsets.UTF_8);
    }

    private List<EvaluationRow> concat(List<EvaluationRow> first, List<EvaluationRow> second) {
        List<EvaluationRow> rows = new ArrayList<>(first.size() + second.size());
        rows.addAll(first);
        rows.addAll(second);
        return rows;
    }

    private List<String> metricCsvRow(
            LocalDate date,
            String gitCommit,
            String run,
            String threshold,
            String metric,
            long numerator,
            long denominator) {
        List<String> row = new ArrayList<>(java.util.Collections.nCopies(36, ""));
        row.set(0, "metric");
        row.set(1, date.toString());
        row.set(2, gitCommit);
        row.set(3, run);
        row.set(12, threshold);
        row.set(29, metric);
        row.set(30, Long.toString(numerator));
        row.set(31, Long.toString(denominator));
        row.set(32, denominator == 0 ? "n/a" : new Rational(
                BigInteger.valueOf(numerator), BigInteger.valueOf(denominator)).toString());
        return row;
    }

    private String csvCell(String value) {
        if (value == null) {
            return "";
        }
        return "\"" + value.replace("\"", "\"\"") + "\"";
    }

    private void cleanup(
            UUID userId,
            List<Document> documents,
            VectorStoreService vectorStoreService,
            DocumentRepository documentRepository,
            UserRepository userRepository) throws InterruptedException {
        waitForIngestionTermination(documentRepository, documents);
        boolean vectorCleanupFailed = false;
        for (Document document : documents) {
            try {
                vectorStoreService.deleteDocument(userId, document.getId());
            } catch (Exception e) {
                vectorCleanupFailed = true;
            }
        }
        if (vectorCleanupFailed) {
            throw new IllegalStateException("One or more eval vector prefixes could not be deleted.");
        }
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (System.nanoTime() < deadline) {
            boolean allVectorsDeleted = true;
            for (Document document : documents) {
                if (!vectorStoreService.retrieveRaw(
                        userId, "evaluation cleanup verification", document.getId()).isEmpty()) {
                    allVectorsDeleted = false;
                }
            }
            if (allVectorsDeleted) {
                break;
            }
            Thread.sleep(500);
        }
        for (Document document : documents) {
            if (!vectorStoreService.retrieveRaw(
                    userId, "evaluation cleanup verification", document.getId()).isEmpty()) {
                throw new IllegalStateException("Evaluation vectors remain after cleanup.");
            }
        }
        documentRepository.deleteAllById(documents.stream().map(Document::getId).toList());
        for (Document document : documents) {
            if (documentRepository.existsById(document.getId())) {
                throw new IllegalStateException("Evaluation document rows remain after cleanup.");
            }
        }
        userRepository.deleteById(userId);
        if (userRepository.existsById(userId)) {
            throw new IllegalStateException("Evaluation user row remains after cleanup.");
        }
    }

    private void waitForIngestionTermination(DocumentRepository repository, List<Document> documents)
            throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(DOCUMENT_READY_TIMEOUT_SECONDS).toNanos();
        while (System.nanoTime() < deadline) {
            boolean allTerminal = true;
            for (Document document : documents) {
                Document current = repository.findById(document.getId())
                        .orElseThrow(() -> new IllegalStateException("An evaluation document row disappeared."));
                if (current.getStatus() == DocumentStatus.PENDING
                        || current.getStatus() == DocumentStatus.PROCESSING) {
                    allTerminal = false;
                }
            }
            if (allTerminal) {
                return;
            }
            Thread.sleep(500);
        }
        throw new IllegalStateException("Cannot safely clean up while document ingestion is still active.");
    }

    private long estimateReservedTokens(String query) {
        long inputUpperBound = (PromptTemplates.WEAK_RETRIEVAL_REWRITE_SYSTEM + query)
                .getBytes(StandardCharsets.UTF_8).length;
        return inputUpperBound + 1024 + EVALUATION_REPHRASE_MAX_TOKENS;
    }

    private List<EvaluationRow> rowsWithoutGroq(
            Map<String, ObservedQuestion> initialObservations, RagProperties ragProperties) {
        return initialObservations.values().stream()
                .map(observation -> {
                    List<RetrievedChunk> raw = observation.rawResults();
                    boolean needsRetry = observation.error() == null
                            && filter(raw, ragProperties.similarityThreshold(),
                                    ragProperties.relativeScoreCutoff(), true).isEmpty();
                    return new EvaluationRow(
                            observation.question(),
                            raw,
                            raw,
                            true,
                            false,
                            observation.latencyNanos(),
                            needsRetry ? "GroqCredentialsMissing" : observation.error());
                })
                .toList();
    }

    private String readGitCommit(Path repositoryRoot) throws IOException, InterruptedException {
        Process process = new ProcessBuilder("git", "rev-parse", "HEAD")
                .directory(repositoryRoot.toFile())
                .redirectErrorStream(true)
                .start();
        String commit = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        if (process.waitFor() != 0 || !commit.matches("[0-9a-fA-F]{40}")) {
            throw new IllegalStateException("Could not read the current git commit.");
        }
        return commit.toLowerCase(Locale.ROOT);
    }

    private String nanosToMillis(Long nanos) {
        if (nanos == null) {
            return "n/a";
        }
        return java.math.BigDecimal.valueOf(nanos, 6).stripTrailingZeros().toPlainString();
    }

    private record Question(
            String id,
            String question,
            String expectedPhrase,
            String document,
            String type,
            String account,
            String note) {}

    private record ObservedQuestion(
            Question question,
            List<RetrievedChunk> rawResults,
            long latencyNanos,
            String error) {}

    private record EvaluationRow(
            Question question,
            List<RetrievedChunk> initialResults,
            List<RetrievedChunk> finalResults,
            boolean retryEnabledRun,
            boolean retryAttempted,
            long latencyNanos,
            String error) {}

    private record EndToEndCase(
            Question question,
            Double topScore,
            String topDocument,
            List<RetrievedChunk> context) {}

    private record EndToEndRow(
            Question question,
            Double topScore,
            String topDocument,
            boolean refused,
            String answerText,
            long latencyNanos,
            String error) {}

    private record EndToEndRun(List<EndToEndRow> rows, long groqCalls) {}

    private record RetryRun(List<EvaluationRow> rows, long groqCalls) {}

    private record ThresholdMetrics(double threshold, QuestionMetrics metrics, Rational balancedAccuracy) {}

    private record QuestionMetrics(
            int relevantCount,
            int offTopicCount,
            int hitAt1,
            int hitAt3,
            int hitAt5,
            int relevantBlocked,
            int offTopicBlocked,
            Rational meanReciprocalRank) {

        String hitRate(int hits) {
            return new Rational(BigInteger.valueOf(hits), BigInteger.valueOf(Math.max(1, relevantCount)))
                    .ratioPercent(hits, relevantCount);
        }

        String relevantBlockedRate() {
            return new Rational(BigInteger.valueOf(relevantBlocked), BigInteger.valueOf(Math.max(1, relevantCount)))
                    .ratioPercent(relevantBlocked, relevantCount);
        }

        String offTopicBlockedRate() {
            return new Rational(BigInteger.valueOf(offTopicBlocked), BigInteger.valueOf(Math.max(1, offTopicCount)))
                    .ratioPercent(offTopicBlocked, offTopicCount);
        }

        Rational relevantPassRate() {
            return new Rational(
                    BigInteger.valueOf(relevantCount - relevantBlocked),
                    BigInteger.valueOf(Math.max(1, relevantCount)));
        }

        Rational offTopicBlockRate() {
            return new Rational(
                    BigInteger.valueOf(offTopicBlocked),
                    BigInteger.valueOf(Math.max(1, offTopicCount)));
        }
    }

    private record Rational(BigInteger numerator, BigInteger denominator)
            implements Comparable<Rational> {
        private static final Rational ZERO = new Rational(BigInteger.ZERO, BigInteger.ONE);

        private Rational {
            if (denominator.signum() == 0) {
                throw new IllegalArgumentException("Rational denominator cannot be zero.");
            }
            if (denominator.signum() < 0) {
                numerator = numerator.negate();
                denominator = denominator.negate();
            }
            BigInteger gcd = numerator.gcd(denominator);
            numerator = numerator.divide(gcd);
            denominator = denominator.divide(gcd);
        }

        Rational add(Rational other) {
            return new Rational(
                    numerator.multiply(other.denominator).add(other.numerator.multiply(denominator)),
                    denominator.multiply(other.denominator));
        }

        Rational divide(int divisor) {
            return new Rational(numerator, denominator.multiply(BigInteger.valueOf(divisor)));
        }

        String percent() {
            return new Rational(numerator.multiply(BigInteger.valueOf(100)), denominator).toString() + "%";
        }

        String ratioPercent(long rawNumerator, long rawDenominator) {
            if (rawDenominator == 0) {
                return "0/0 (n/a)";
            }
            Rational percentage = new Rational(
                    BigInteger.valueOf(rawNumerator).multiply(BigInteger.valueOf(100)),
                    BigInteger.valueOf(rawDenominator));
            return rawNumerator + "/" + rawDenominator + " (" + percentage + "%)";
        }

        @Override
        public int compareTo(Rational other) {
            return numerator.multiply(other.denominator).compareTo(other.numerator.multiply(denominator));
        }

        @Override
        public String toString() {
            return denominator.equals(BigInteger.ONE) ? numerator.toString() : numerator + "/" + denominator;
        }
    }

    private static final class TokenPacer {
        private final long maximumTokensPerMinute;
        private final Deque<Reservation> reservations = new ArrayDeque<>();

        private TokenPacer(long maximumTokensPerMinute) {
            this.maximumTokensPerMinute = maximumTokensPerMinute;
        }

        private void reserve(long tokens) throws InterruptedException {
            if (tokens > maximumTokensPerMinute) {
                throw new IllegalStateException("An evaluation rephrase exceeds the token pacing limit.");
            }
            while (true) {
                long now = System.nanoTime();
                while (!reservations.isEmpty()
                        && now - reservations.getFirst().timestampNanos() >= Duration.ofMinutes(1).toNanos()) {
                    reservations.removeFirst();
                }
                long reserved = reservations.stream().mapToLong(Reservation::tokens).sum();
                if (reserved + tokens <= maximumTokensPerMinute) {
                    reservations.addLast(new Reservation(now, tokens));
                    return;
                }
                long waitNanos = Duration.ofMinutes(1).toNanos()
                        - (now - reservations.getFirst().timestampNanos());
                long waitMillis = Math.max(1, Duration.ofNanos(waitNanos).toMillis());
                Thread.sleep(waitMillis);
            }
        }
    }

    private record Reservation(long timestampNanos, long tokens) {}

}
