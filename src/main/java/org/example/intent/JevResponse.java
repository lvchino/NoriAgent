package org.example.intent;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.Map;

/**
 * Jev /v1/systemone 响应体（仅覆盖本项目关心的 Choice 字段）。
 *
 * <p>参考官方文档，成功响应形如：</p>
 * <pre>
 * {
 *   "model": "jev-1.13.0",
 *   "answers": {
 *     "&lt;id&gt;": {
 *       "type": "choice",
 *       "choice": "&lt;option&gt;",
 *       "confidence": 0.83,
 *       "probabilities": { "&lt;option&gt;": 0.83, ... }
 *     }
 *   },
 *   "usage": { "input_tokens": 428, "output_tokens": 73 }
 * }
 * </pre>
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class JevResponse {

    @JsonProperty("model")
    private String model;

    @JsonProperty("answers")
    private Map<String, Answer> answers;

    @JsonProperty("usage")
    private Usage usage;

    public String getModel() {
        return model;
    }

    public void setModel(String model) {
        this.model = model;
    }

    public Map<String, Answer> getAnswers() {
        return answers;
    }

    public void setAnswers(Map<String, Answer> answers) {
        this.answers = answers;
    }

    public Usage getUsage() {
        return usage;
    }

    public void setUsage(Usage usage) {
        this.usage = usage;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Answer {
        @JsonProperty("type")
        private String type;

        /** Choice 类型：选中的 option key */
        @JsonProperty("choice")
        private String choice;

        @JsonProperty("confidence")
        private Double confidence;

        @JsonProperty("probabilities")
        private Map<String, Double> probabilities;

        public String getType() {
            return type;
        }

        public void setType(String type) {
            this.type = type;
        }

        public String getChoice() {
            return choice;
        }

        public void setChoice(String choice) {
            this.choice = choice;
        }

        public Double getConfidence() {
            return confidence;
        }

        public void setConfidence(Double confidence) {
            this.confidence = confidence;
        }

        public Map<String, Double> getProbabilities() {
            return probabilities;
        }

        public void setProbabilities(Map<String, Double> probabilities) {
            this.probabilities = probabilities;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Usage {
        @JsonProperty("input_tokens")
        private Integer inputTokens;

        @JsonProperty("output_tokens")
        private Integer outputTokens;

        public Integer getInputTokens() {
            return inputTokens;
        }

        public void setInputTokens(Integer inputTokens) {
            this.inputTokens = inputTokens;
        }

        public Integer getOutputTokens() {
            return outputTokens;
        }

        public void setOutputTokens(Integer outputTokens) {
            this.outputTokens = outputTokens;
        }
    }
}
