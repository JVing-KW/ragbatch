package com.example.ragbatch;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.ai.document.Document;

/**
 * 법령 본문(국가법령정보센터에서 복사·저장한 텍스트)을 <b>조문과 항 단위</b>로 나눈다.
 * <b>RagTest 의 com.example.ragtest.law.LawChunker 와 똑같아야 한다</b> (LawChunkerTest 의 기대값으로 맞춰 본다).
 *
 * <pre>
 * 형법
 * [시행 2024. 2. 9.] [법률 제19582호, 2023. 8. 8., 일부개정]
 * 제1편 총칙
 * 제1장 형법의 적용범위
 * 제1조(범죄의 성립과 처벌) ① 범죄의 성립과 처벌은 행위 시의 법률에 따른다.
 * ② 범죄 후 법률이 변경되어 ...
 * 제5조 삭제 &lt;2020. 12. 8.&gt;
 * 부칙 &lt;...&gt;        ← 여기부터는 자르지 않는다 (부칙마다 제1조가 다시 나와 키가 겹친다)
 * </pre>
 *
 * <ul>
 *   <li>항(①, ② …)이 있으면 항마다 청크 하나, 없으면 조문 전체가 청크 하나. 호(1. 2. …)는 항에 포함</li>
 *   <li>"제5조 삭제" 처럼 삭제된 조문은 청크를 만들지 않는다 (이전 버전에 있었으면 벡터 DB 에서 지워진다)</li>
 *   <li>청크 id = (문서 이름, "law", 조문·항 키)의 UUID. <b>버전이 들어가지 않으므로</b> 개정돼도 같은 조·항은
 *       같은 행이 수정(upsert)된다</li>
 *   <li>청크 텍스트 첫 줄에 법령 이름과 편·장·절을 붙여 청크 하나만 봐도 어느 법의 어느 조문인지 알 수 있게 한다</li>
 *   <li>{@code chunk_hash} = 청크 텍스트의 SHA-256. 개정 때 이 값이 같은 청크는 다시 임베딩하지 않는다</li>
 * </ul>
 */
public final class LawChunker {

    public static final String DOC_TYPE = "law";

    /** 제250조(살인, 존속살해) ① …  / 제10조의2(제목) … — 제목 안 괄호 한 겹까지 허용 */
    private static final Pattern ARTICLE = Pattern.compile(
            "^제(\\d+)조(?:의(\\d+))?\\s*\\(((?:[^()]|\\([^()]*\\))*)\\)\\s*(.*)$");
    /** 제5조 삭제 <2020. 12. 8.> */
    private static final Pattern DELETED = Pattern.compile("^제(\\d+)조(?:의(\\d+))?\\s*삭제.*$");
    /** 제1편 총칙 / 제24장 살인의 죄 / 제1절 … / 제1관 … */
    private static final Pattern STRUCTURE = Pattern.compile("^제\\d+(?:편|장|절|관)(?:의\\d+)?(?:\\s+.*)?$");
    private static final Pattern ADDENDA = Pattern.compile("^부\\s*칙(?:\\s.*)?$");
    private static final Pattern EFFECTIVE = Pattern.compile("\\[시행\\s*([0-9][0-9.\\s]*[0-9]\\.?)\\s*\\]");
    private static final List<String> LEVELS = List.of("편", "장", "절", "관");

    private LawChunker() {
    }

    /** 조문·항 하나. key 예: "제250조 제1항", 항이 없는 조문은 "제10조" */
    public record Unit(int index, String key, String article, String articleTitle, int paragraph, String heading,
                       String text) {
    }

    public record Parsed(String lawTitle, String effectiveDate, List<Unit> units) {
    }

    /**
     * 원본을 청크로 만든다. 같은 입력이면 항상 같은 청크·id·해시가 나온다.
     *
     * @param name       문서 이름 (NFC)
     * @param version    원본 버전 (메타데이터에만 들어가고 id 에는 들어가지 않는다)
     * @param text       정규화한 원본
     * @param rawHash    원본 전체의 SHA-256
     * @param uploadedAt 원본 저장 시각
     */
    public static List<Document> chunksOf(String name, int version, String text, String rawHash, Instant uploadedAt) {
        Parsed parsed = parse(text, name);
        String parentId = uuid(name + "\u0000" + DOC_TYPE);
        List<Document> chunks = new ArrayList<>(parsed.units().size());
        for (Unit u : parsed.units()) {
            String chunkText = chunkText(parsed.lawTitle(), u);
            Map<String, Object> metadata = new HashMap<>();
            metadata.put("source", name);
            metadata.put("doc_type", DOC_TYPE);
            metadata.put("uploaded_at", uploadedAt.toString());
            metadata.put("version", version);
            metadata.put("content_hash", rawHash);
            metadata.put("chunk_hash", sha256(chunkText));
            metadata.put("chunk_key", u.key());
            metadata.put("chunk_index", u.index());
            metadata.put("parent_document_id", parentId);
            metadata.put("law_title", parsed.lawTitle());
            metadata.put("article", u.article());
            metadata.put("article_title", u.articleTitle());
            metadata.put("paragraph", u.paragraph());
            if (!u.heading().isEmpty()) {
                metadata.put("heading", u.heading());
            }
            if (parsed.effectiveDate() != null) {
                metadata.put("effective_date", parsed.effectiveDate());
            }
            chunks.add(Document.builder().id(chunkId(name, u.key())).text(chunkText).metadata(metadata).build());
        }
        return chunks;
    }

    /**
     * 새 청크와 벡터 DB 에 이미 있는 청크(id → chunk_hash)를 비교한다.
     *
     * @param toEmbed   새로 생겼거나 내용이 바뀐 조·항 → 임베딩해서 upsert (같은 id 면 그 행이 수정된다)
     * @param unchanged 내용이 같은 조·항 → 임베딩 없이 메타데이터(버전 등)만 고친다
     * @param removed   새 원본에 없는 청크 id (삭제된 조문, 예전 방식으로 자른 청크) → 지운다
     */
    public record Diff(List<Document> toEmbed, List<Document> unchanged, List<String> removed, int added, int updated) {

        public boolean isEmpty() {
            return toEmbed.isEmpty() && removed.isEmpty();
        }
    }

    public static Diff diff(List<Document> chunks, Map<String, String> existingHashes) {
        List<Document> toEmbed = new ArrayList<>();
        List<Document> unchanged = new ArrayList<>();
        Set<String> ids = new LinkedHashSet<>();
        int added = 0;
        for (Document d : chunks) {
            ids.add(d.getId());
            String old = existingHashes.get(d.getId());
            if (!existingHashes.containsKey(d.getId())) {
                added++;
                toEmbed.add(d);
            } else if (d.getMetadata().get("chunk_hash").equals(old)) {
                unchanged.add(d);
            } else {
                toEmbed.add(d);
            }
        }
        List<String> removed = existingHashes.keySet().stream().filter(id -> !ids.contains(id)).sorted().toList();
        return new Diff(List.copyOf(toEmbed), List.copyOf(unchanged), removed, added, toEmbed.size() - added);
    }

    public static String chunkId(String name, String key) {
        return uuid(name + "\u0000" + DOC_TYPE + "\u0000" + key);
    }

    static String chunkText(String lawTitle, Unit u) {
        String context = u.heading().isEmpty() ? lawTitle : lawTitle + " " + u.heading();
        return context + "\n" + u.article() + "(" + u.articleTitle() + ") " + u.text();
    }

    /** @throws IllegalArgumentException 조문을 하나도 못 찾았거나 같은 조문·항이 두 번 나올 때 */
    public static Parsed parse(String text, String fallbackTitle) {
        String[] lines = text.split("\n", -1);
        String lawTitle = null;
        String effectiveDate = null;
        String[] heading = new String[LEVELS.size()];
        List<Unit> units = new ArrayList<>();
        Set<String> keys = new LinkedHashSet<>();

        String article = null;
        String articleTitle = null;
        String articleHeading = "";
        List<String> body = new ArrayList<>();

        for (String rawLine : lines) {
            String line = rawLine.strip();
            if (line.isEmpty()) {
                continue;
            }
            if (ADDENDA.matcher(line).matches()) {
                break;
            }
            Matcher a = ARTICLE.matcher(line);
            boolean isArticle = a.matches();
            boolean isDeleted = !isArticle && DELETED.matcher(line).matches();
            boolean isStructure = !isArticle && !isDeleted && STRUCTURE.matcher(line).matches();

            if (isArticle || isDeleted || isStructure) {
                if (article != null) {
                    addUnits(units, keys, article, articleTitle, articleHeading, body);
                    article = null;
                    body = new ArrayList<>();
                }
            }
            if (isStructure) {
                int level = LEVELS.indexOf(line.replaceFirst("^제\\d+(편|장|절|관).*$", "$1"));
                heading[level] = line.replaceAll("\\s+", " ");
                for (int i = level + 1; i < heading.length; i++) {
                    heading[i] = null;
                }
            } else if (isArticle) {
                article = "제" + a.group(1) + "조" + (a.group(2) == null ? "" : "의" + a.group(2));
                articleTitle = a.group(3).strip();
                articleHeading = joinHeading(heading);
                if (!a.group(4).isBlank()) {
                    body.add(a.group(4).strip());
                }
            } else if (!isDeleted) {
                if (article != null) {
                    body.add(line);
                } else if (units.isEmpty()) {
                    // 첫 조문 앞: 법령 이름과 [시행 …] 줄
                    Matcher e = EFFECTIVE.matcher(line);
                    if (e.find() && effectiveDate == null) {
                        effectiveDate = e.group(1).replaceAll("\\s+", " ").strip();
                    } else if (lawTitle == null && !line.startsWith("[")) {
                        lawTitle = line;
                    }
                }
            }
        }
        if (article != null) {
            addUnits(units, keys, article, articleTitle, articleHeading, body);
        }
        if (units.isEmpty()) {
            throw new IllegalArgumentException("조문(예: 제1조(목적) …)을 찾지 못했습니다");
        }
        if (lawTitle == null) {
            lawTitle = fallbackTitle.replaceFirst("\\.[A-Za-z0-9]{1,5}$", "");
        }
        return new Parsed(lawTitle, effectiveDate, List.copyOf(units));
    }

    /** 조문 본문을 항(①, ② …)으로 나눈다. 항 번호는 1부터 차례로 나올 때만 항으로 본다 (본문 속 기호와 구분) */
    private static void addUnits(List<Unit> units, Set<String> keys, String article, String title, String heading,
                                 List<String> body) {
        String joined = String.join("\n", body);
        List<int[]> starts = new ArrayList<>();   // {위치, 항 번호}
        int expected = 1;
        for (int i = 0; i < joined.length(); i++) {
            int n = circled(joined.charAt(i));
            if (n == expected && (i == 0 || Character.isWhitespace(joined.charAt(i - 1)))) {
                starts.add(new int[]{i, n});
                expected++;
            }
        }
        if (starts.isEmpty()) {
            add(units, keys, article, title, 0, heading, joined);
            return;
        }
        String intro = joined.substring(0, starts.getFirst()[0]).strip();
        if (!intro.isEmpty()) {
            add(units, keys, article, title, 0, heading, intro);
        }
        for (int s = 0; s < starts.size(); s++) {
            int from = starts.get(s)[0];
            int to = s + 1 < starts.size() ? starts.get(s + 1)[0] : joined.length();
            add(units, keys, article, title, starts.get(s)[1], heading, joined.substring(from, to).strip());
        }
    }

    private static void add(List<Unit> units, Set<String> keys, String article, String title, int paragraph,
                            String heading, String text) {
        String key = paragraph == 0 ? article : article + " 제" + paragraph + "항";
        if (!keys.add(key)) {
            throw new IllegalArgumentException("같은 조문·항이 두 번 나옵니다: " + key);
        }
        units.add(new Unit(units.size(), key, article, title, paragraph, heading, text));
    }

    private static String joinHeading(String[] heading) {
        StringBuilder sb = new StringBuilder();
        for (String h : heading) {
            if (h != null) {
                sb.append(sb.isEmpty() ? "" : " > ").append(h);
            }
        }
        return sb.toString();
    }

    /** ①~⑳, ㉑~㉟, ㊱~㊿ → 1~50, 그 밖은 0 */
    static int circled(char c) {
        if (c >= '①' && c <= '⑳') {
            return c - '①' + 1;
        }
        if (c >= '㉑' && c <= '㉟') {
            return c - '㉑' + 21;
        }
        if (c >= '㊱' && c <= '㊿') {
            return c - '㊱' + 36;
        }
        return 0;
    }

    /** 메타데이터(문자열·숫자 값만)를 JSON 으로. 임베딩 없이 메타데이터만 고칠 때 쓴다 */
    public static String metadataJson(Map<String, Object> metadata) {
        StringBuilder sb = new StringBuilder("{");
        metadata.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(e -> {
            if (sb.length() > 1) {
                sb.append(',');
            }
            sb.append(quote(e.getKey())).append(':');
            Object v = e.getValue();
            sb.append(v instanceof Number ? v.toString() : quote(String.valueOf(v)));
        });
        return sb.append('}').toString();
    }

    private static String quote(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.append('"').toString();
    }

    private static String uuid(String s) {
        return UUID.nameUUIDFromBytes(s.getBytes(StandardCharsets.UTF_8)).toString();
    }

    static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
