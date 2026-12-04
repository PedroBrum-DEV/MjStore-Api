# Compila com Maven e roda numa imagem enxuta, sem root. O build do Docker NÃO foi testado no ambiente em que isto foi escrito:
# se falhar, o erro aparece nos logs de build da hospedagem. Mande a mensagem para corrigir.
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /app
COPY pom.xml .
COPY src ./src
RUN mvn -q -B package -DskipTests

FROM eclipse-temurin:21-jre
# pg_dump/pg_restore (só usados se BACKUP_DIR estiver definido). A versão do cliente precisa ser IGUAL OU MAIOR que a do banco;
# o Supabase usa 15 ou 17. No Render o disco some a cada reinício (a menos que se contrate um disco): o backup fica no GitHub (.github/workflows/backup-banco.yml).
RUN apt-get update && apt-get install -y --no-install-recommends postgresql-client ca-certificates && rm -rf /var/lib/apt/lists/* \
 && useradd --system --uid 10001 --create-home mjstore
WORKDIR /app
COPY --from=build /app/target/mjstore-backend.jar app.jar
USER mjstore
# Memória baixa (Render Starter: 512 MB): heap limitado, coletor simples, compilador leve.
ENV APP_ENV=production JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=70 -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -Dfile.encoding=UTF-8"
EXPOSE 10000
ENTRYPOINT ["java", "-jar", "app.jar"]
