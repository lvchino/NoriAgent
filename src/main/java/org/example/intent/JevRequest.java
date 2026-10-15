package org.example.intent;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Jev /v1/systemone 请求体（本项目仅使用 Choice 一种原语）。
 *
 * <p>结构严格对齐 TypeSafe 官方文档（docs.typesafe.ai/introduction/quickstart）：</p>
 * <pre>
 * {
 *   "model": "jev-latest",
 *   "state": { ... } | "...",
 *   "questions": {
 *     "&lt;id&gt;": {
 *       "type": "choice",
 *       "instructions": "...",
 *       "criteria": { "&lt;option&gt;": "&lt;description&gt;", ... }
 *     }
 *   }
 * }
 * </pre>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class JevRequest {

    @JsonProperty("model")
    private String model;

    /** 上下文证据；可以是字符串或结构化对象。本项目使用结构化对象，字段见 {@link State} */
    @JsonProperty("state")
    private Object state;

    @JsonProperty("questions")
    private Map<String, Question> questions = new LinkedHashMap<>();

    public String getModel() {
        return model;
    }

    public void setModel(String model) {
        this.model = model;
    }

    public Object getState() {
        return state;
    }

    public void setState(Object state) {
        this.state = state;
    }

    public Map<String, Question> getQuestions() {
        return questions;
    }

    public void setQuestions(Map<String, Question> questions) {
        this.questions = questions;
    }

    /** Choice 类型问题 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class Question {
        /** 固定为 "choice" */
        @JsonProperty("type")
        private String type = "choice";

        /** 判定说明；等价于官方 SDK 中 Choice.instructions */
        @JsonProperty("instructions")
        private String instructions;

        /**
         * 选项字典：key 为选项标识（会作为 response.answers.&lt;id&gt;.choice 返回），
         * value 为该选项的判定说明。
         */
        @JsonProperty("criteria")
        private Map<String, String> criteria = new LinkedHashMap<>();

        public Question() {
        }

        public Question(String instructions, Map<String, String> criteria) {
            this.instructions = instructions;
            if (criteria != null) {
                this.criteria = new LinkedHashMap<>(criteria);
            }
        }

        public String getType() {
            return type;
        }

        public void setType(String type) {
            this.type = type;
        }

        public String getInstructions() {
            return instructions;
        }

        public void setInstructions(String instructions) {
            this.instructions = instructions;
        }

        public Map<String, String> getCriteria() {
            return criteria;
        }

        public void setCriteria(Map<String, String> criteria) {
            this.criteria = criteria;
        }
    }

    /**
     * 意图识别使用的结构化 state。
     * 只包含判定所需的最少字段，避免把完整聊天内容/敏感运维数据发往第三方接口。
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class State {
        /** 本轮用户问题（可能被截断） */
        @JsonProperty("current_question")
        private String currentQuestion;

        /** 最近若干轮历史对话摘要（role + 截断后的 content） */
        @JsonProperty("recent_history")
        private java.util.List<HistoryTurn> recentHistory;

        public String getCurrentQuestion() {
            return currentQuestion;
        }

        public void setCurrentQuestion(String currentQuestion) {
            this.currentQuestion = currentQuestion;
        }

        public java.util.List<HistoryTurn> getRecentHistory() {
            return recentHistory;
        }

        public void setRecentHistory(java.util.List<HistoryTurn> recentHistory) {
            this.recentHistory = recentHistory;
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class HistoryTurn {
        @JsonProperty("role")
        private String role;

        @JsonProperty("content")
        private String content;

        public HistoryTurn() {
        }

        public HistoryTurn(String role, String content) {
            this.role = role;
            this.content = content;
        }

        public String getRole() {
            return role;
        }

        public void setRole(String role) {
            this.role = role;
        }

        public String getContent() {
            return content;
        }

        public void setContent(String content) {
            this.content = content;
        }
    }
}
