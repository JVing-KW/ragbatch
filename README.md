# ragbatch

[RagTest](https://github.com/JVing-KW/RagTest)의 큰 문서를 **정해진 시간에 나눠서 임베딩하고 pgvector에 저장**하는 배치 서버입니다.

## 왜 따로 두나
- RagTest는 청크가 9개 이상(한글 A4 약 3장)인 문서를 받으면 원본만 저장하고 대기열에 넣은 뒤 바로 응답합니다. 그래서 큰 문서는 Colab이 꺼져 있어도 올릴 수 있습니다.
- 임베딩은 이 서버가 정해진 시간(기본: 매일 저녁 9시)에 합니다. 이 Mac의 Ollama(`bge-m3`)를 쓰므로 Colab이 필요 없습니다.
- 두 서버는 RDS만 함께 쓰고 서로 직접 호출하지 않습니다. 한쪽이 꺼져 있어도 요청이 사라지지 않습니다.

```
[EC2] RagTest ── 큰 문서 업로드 ──▶ RDS: document_raw(원본) + ingest_request(PENDING)
                                        ▲
[Mac] ragbatch (매일 21:00) ────────────┘ PENDING 가져가기
        │  Spring Batch: 원본 → 청크 → 10개씩 임베딩·저장·커밋 → 이전 버전 청크 삭제
        └─ Ollama bge-m3 (localhost:11434)
```

## 법령 (조문·항 단위)
RagTest 에서 "법령으로 등록"(`type=law`)한 문서는 `document_raw.doc_type = law` 이고, `LawChunker` 로 자릅니다.
- 청크 하나 = 항 하나(①, ② …), 항이 없으면 조문 전체. 삭제된 조문과 부칙은 뺍니다
- 청크 id = (문서 이름, `law`, `제4조의2 제1항`)의 UUID. 버전이 없어서 개정돼도 같은 조·항은 **같은 행이 수정(update)**됩니다
- `embedStep`: 벡터 DB 의 `chunk_hash` 와 비교해 **새로 생겼거나 바뀐 조·항만** 임베딩·저장
- `cleanupStep`: 그대로인 조·항은 메타데이터(버전)만 고치고, 새 원본에 없는 조·항은 지웁니다
- 다시 시작하면 비교를 새로 하므로 이미 고친 조·항은 저절로 빠집니다 (읽은 개수는 저장하지 않음)

## 처리 규칙
| 상황 | 동작 |
|---|---|
| Ollama가 응답하지 않음 | 아무것도 가져가지 않고 다음 실행까지 기다림 (`PENDING` 그대로) |
| 처리 도중 실패 | `FAILED` + 원인 기록. 이전 버전 청크는 남아 있어 검색은 계속됨 |
| RagTest 지식 화면에서 "다시 대기열에" | `PENDING`으로 돌아가고, 다음 실행 때 **마지막으로 커밋한 묶음 다음부터** 이어서 처리 |
| 처리 도중 이 서버가 꺼짐 | 다음 시작 때 `PENDING`으로 되돌리고 배치 이력을 정리. 다음 실행 때 이어서 처리 |
| 법령 요청 | 바뀐 조·항만 임베딩 (위 "법령" 참고) |
| 대기 중에 같은 문서의 새 버전이 저장됨 | 오래된 요청은 `CANCELED` |
| Ollama가 처리 도중 꺼짐 | 남은 요청은 다음 실행으로 미룸 |

일반 문서의 청크 id는 (문서 이름, 버전, 순번)의 UUID라서 같은 청크를 다시 넣으면 덮어씁니다(upsert). 재시작해도 중복되지 않습니다.

## 실행
```bash
cp .env.example .env        # RagTest 와 같은 DB 값, OLLAMA_BASE_URL=http://127.0.0.1:11434
deploy/install-mac.sh       # 빌드 → ~/.local/ragbatch 설치 → 로그인할 때마다 자동 실행 (Ollama 포함)
deploy/run-now.sh           # 정해진 시간을 기다리지 않고 지금 한 번 처리
deploy/install-mac.sh --uninstall   # 자동 실행 해제
```
- 로그: `~/Library/Logs/ragbatch.log`, `~/Library/Logs/ollama.log`
- Mac이 잠자기 상태이면 그 시각의 실행은 건너뜁니다. 다음 날 같은 시각에 처리하거나 `deploy/run-now.sh`로 바로 처리합니다.
- 시작에 약 2분 걸립니다 (이 Mac의 Java가 Intel용이라 Rosetta로 실행). `run-now.sh`도 마찬가지입니다.
- 코드를 바꾸면 `deploy/install-mac.sh`를 다시 실행해야 설치된 jar가 바뀝니다.
- 새 코드는 `document_raw.doc_type` 컬럼이 필요합니다. RagTest 새 버전이 먼저 한 번 켜져서 컬럼을 만든 뒤에 설치합니다.

## 설정 (`.env`)
| 변수 | 기본값 | 설명 |
|---|---|---|
| `DB_*` | - | RagTest와 같은 RDS |
| `OLLAMA_BASE_URL` | `http://127.0.0.1:11434` | 임베딩 서버. Colab을 쓰려면 ngrok 주소 |
| `OLLAMA_EMBEDDING_MODEL`, `EMBEDDING_DIMENSIONS`, `VECTOR_TABLE` | `bge-m3`, 1024, `vector_store_bge_m3` | RagTest와 같아야 함 |
| `RAGBATCH_CRON` | `0 0 21 * * *` | 실행 시각 (초 분 시 일 월 요일, 한국 시간) |
| `RAGBATCH_CHUNK_SIZE` | 10 | 한 번에 임베딩·커밋하는 청크 수 |
| `RAGBATCH_MAX_REQUESTS` | 20 | 한 번 실행에서 처리할 최대 요청 수 |

## Mac의 Ollama
- macOS 13(Ventura)에서는 최신 Ollama(macOS 14 이상 필요)와 Homebrew 설치가 안 되어, GitHub 공식 릴리스 **v0.5.7** 실행 파일을 체크섬 확인 후 `~/.local/bin/ollama`에 설치했습니다.
- 이 Mac에서 만든 `bge-m3` 벡터와 Colab에서 만든 기존 벡터를 비교하면 코사인 유사도 0.99997 이상으로 같습니다. 기존 청크를 다시 임베딩할 필요가 없습니다.
- 터미널이 Rosetta로 돌고 있어 `arch -arm64`로 실행해야 M1 GPU(Metal)를 씁니다. launchd 서비스는 자동으로 arm64로 실행됩니다.

## 실제로 확인한 것 (2026-12-21)
- 사이트(EC2)에 17청크 시험 문서 → `PENDING` → `run-now.sh` → 39초 만에 `COMPLETED`, 벡터 검색에서 상위로 나옴
- 가짜 임베딩 서버로 중간 실패 → 다시 넣기 → 나머지만 처리
- 법령: 별도 테스트 테이블에서 v1(9개 insert) → v3(수정 1·신설 1·삭제 1, 2개만 임베딩)
- 시험 데이터는 모두 지웠습니다

## RagTest와 맞춰야 하는 것
- **청크 규칙** (`ChunkSplitter` ↔ RagTest `DocumentIngestionService.chunksOf`): 분할 크기 500토큰/겹침 50, id 규칙, 메타데이터. `ChunkSplitterTest`가 RagTest에서 뽑은 기대값과 비교합니다. RagTest의 규칙을 바꾸면 여기도 바꾸고 기대값을 다시 뽑습니다.
- **법령 규칙** (`LawChunker` ↔ RagTest `law/LawChunker`): 파일 내용이 package 줄과 주석 한 줄 말고는 같습니다. 두 프로젝트의 `LawChunkerTest.FINGERPRINT`(가상 법령 예제로 만든 청크 전체의 해시)가 같아야 합니다.
- **테이블** (`IngestStore`): `ingest_request`, `document_raw`는 RagTest가 만듭니다(JPA). 컬럼을 바꾸면 SQL도 맞춥니다. 메타데이터 수정·삭제 SQL은 RagTest `DocumentQueryService`와 같습니다.
- Spring Batch 실행 이력(`batch_*` 테이블)은 이 서버가 만듭니다.

## 구성
| 파일 | 역할 |
|---|---|
| `IngestRunner` | 스케줄(cron) 실행, 요청 가져가기(claim), 작업 실행, 결과 기록, 중단된 작업 정리 |
| `IngestJobConfig` | `documentIngestJob`: `embedStep`(원본 → 청크 → 임베딩·저장) → `cleanupStep`(이전 버전 삭제) |
| `ChunkSplitter` | RagTest와 같은 청크 분할 (일반 문서) |
| `LawChunker` | 법령 조문·항 분할, 기존 청크와 비교 (RagTest와 같은 코드) |
| `IngestStore` | `ingest_request`, `document_raw`, 벡터 테이블 SQL |
| `OllamaHealth` | Ollama 응답 확인 (`/api/tags`) |

기술: Java 21, Spring Boot 4.2, Spring Batch 6.1, Spring AI 2.1 (Ollama 임베딩, pgvector). 웹 서버 없이 실행합니다(`-Xmx256m`).
