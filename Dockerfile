ARG ARG_COMPILE_BASE_IMAGE=accetto/ubuntu-vnc-xfce-opengl-g3

FROM $ARG_COMPILE_BASE_IMAGE AS build

USER root
RUN apt update && \
    apt upgrade -y && \
    apt install --fix-broken -y wget curl openjdk-21-jdk unzip

RUN rm -rf /usr/lib/jvm/openjdk-21 && \
    ln -s /usr/lib/jvm/java-21-openjdk-amd64 /usr/lib/jvm/openjdk-21

WORKDIR /src

COPY *.gradle.kts gradle.* gradlew /src/
COPY gradle /src/gradle
RUN chmod +x ./gradlew && ./gradlew --version

COPY . /src/
RUN chmod +x ./gradlew && \
    ./gradlew desktop:dist desktop:packrLinux64 --stacktrace

FROM accetto/ubuntu-vnc-xfce-opengl-g3 AS run
WORKDIR /home/headless/Desktop/
COPY --chown=1001:1001 --from=build /src/desktop/build/packr/linux64/* /usr/
COPY --chown=1001:1001 --from=build /src/desktop/build/libs/Unciv-LLM.jar /usr/share/Unciv/Unciv.jar
COPY --chown=1001:1001 --chmod=0755 --from=build /src/desktop/linuxFilesForJar/* /home/headless/Desktop/
USER 1001
CMD [ "/home/headless/Desktop/Unciv.sh" ]
