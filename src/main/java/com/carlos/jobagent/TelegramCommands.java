package com.carlos.jobagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The only things the owner can do by phone: fixed commands, no free-form instructions. */
final class TelegramCommands {
    static final int MAX_QUESTIONS = 10;
    private static final Pattern QUESTION_KEY = Pattern.compile("#([0-9a-f]{16})\\b");
    private static final String HELP = """
            /status - fila e envios das ultimas 24h
            /perguntas - perguntas esperando voce
            /pausar - para os envios
            /continuar - volta a enviar
            Para responder uma pergunta, responda a mensagem dela.""";

    private TelegramCommands() {}

    static List<String> handle(JsonNode message, JobDB db) {
        String text = message.path("text").asText().strip();
        if (text.startsWith("/")) return command(text.split("[\\s@]")[0], db);
        Matcher key = QUESTION_KEY.matcher(message.at("/reply_to_message/text").asText());
        boolean repliesToBot = message.at("/reply_to_message/from/is_bot").asBoolean();
        return List.of(repliesToBot && key.find() ? answer(key.group(1), text, db) : HELP);
    }

    private static List<String> command(String name, JobDB db) {
        return switch (name) {
            case "/status" -> List.of(status(db));
            case "/perguntas" -> {
                List<String> questions = questions(db);
                yield questions.isEmpty() ? List.of("Nenhuma pergunta pendente.") : questions;
            }
            case "/pausar" -> {
                db.putSetting("paused", "1");
                yield List.of("Envios pausados. Um envio ja iniciado termina. Use /continuar para voltar.");
            }
            case "/continuar" -> {
                db.putSetting("paused", "0");
                yield List.of("Envios liberados.");
            }
            default -> List.of(HELP);
        };
    }

    private static String status(JobDB db) {
        return (QueueBridge.isPaused(db) ? "PAUSADO\n" : "")
                + "Na fila: " + db.readyJobs().size()
                + "\nEnviadas nas ultimas 24h: " + db.countSentLast24h() + "/" + Env.integer("MAX_DAILY_APPLICATIONS", 15)
                + "\nPerguntas esperando voce: " + db.pendingQuestions().size();
    }

    static List<String> questions(JobDB db) {
        return db.pendingQuestions().stream().limit(MAX_QUESTIONS).map(TelegramCommands::formatQuestion).toList();
    }

    private static String formatQuestion(ObjectNode question) {
        String label = Json.text(question, "label");
        StringBuilder text = new StringBuilder("Pergunta de ").append(Json.text(question, "jobs")).append(" vaga(s):\n")
                .append(label.length() <= 1000 ? label : label.substring(0, 1000)).append('\n');
        List<String> options = Json.strings(question.get("options"));
        StringBuilder list = new StringBuilder();
        for (int i = 0; i < options.size(); i++) list.append('\n').append(i + 1).append(") ").append(options.get(i));
        if (list.length() > 2500) list = new StringBuilder("\n(").append(options.size()).append(" opcoes; escreva a sua como no site)");
        return text.append(list).append(options.isEmpty() ? "" : "\n").append("\nResponda esta mensagem")
                .append(options.isEmpty() ? "" : " com o numero ou o texto da opcao").append(". #")
                .append(Json.text(question, "question_key")).toString();
    }

    private static String answer(String key, String text, JobDB db) {
        try {
            return "Resposta salva. Vagas de volta na fila: " + db.saveAnswer(key, chosenOption(key, text, db));
        } catch (IllegalArgumentException e) {
            return "Nao salvei: essa resposta nao e uma das opcoes, ou a pergunta nao existe mais. Use /perguntas.";
        }
    }

    /** "2" means the second option, unless an option is literally "2". */
    private static String chosenOption(String key, String text, JobDB db) {
        List<String> options = db.questionOptions(key);
        boolean literal = options.stream().anyMatch(option -> option.strip().equalsIgnoreCase(text));
        if (literal || !text.matches("\\d{1,3}")) return text;
        int index = Integer.parseInt(text) - 1;
        return index >= 0 && index < options.size() ? options.get(index) : text;
    }
}
