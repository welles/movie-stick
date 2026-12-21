# syntax=docker/dockerfile:1

FROM mcr.microsoft.com/dotnet/sdk:10.0 AS build
WORKDIR /src
COPY server/*.props server/global.json server/MovieStick.slnx ./server/
COPY server/MovieStick.Server/MovieStick.Server.csproj ./server/MovieStick.Server/
RUN dotnet restore server/MovieStick.Server/MovieStick.Server.csproj
COPY server/ ./server/
RUN dotnet publish server/MovieStick.Server/MovieStick.Server.csproj -c Release -o /app --no-restore

FROM mcr.microsoft.com/dotnet/aspnet:10.0
WORKDIR /app
ENV ASPNETCORE_HTTP_PORTS=8080 \
    DOTNET_CLI_TELEMETRY_OPTOUT=1
RUN mkdir -p /data /cache && chown -R $APP_UID /data /cache
COPY --from=build /app .
# The Android app of the same commit (CI puts it into android-dist/; empty in a local build), see /api/app.
COPY android-dist/ /app/android/
USER $APP_UID
VOLUME ["/data", "/cache"]
EXPOSE 8080
HEALTHCHECK --interval=30s --timeout=5s --start-period=20s --retries=3 CMD ["dotnet", "MovieStick.Server.dll", "--healthcheck"]

# Commit the image was built from (/healthz, /api/meta). Last, so a new commit only changes this layer.
ARG COMMIT=""
ENV MOVIE_STICK_COMMIT=${COMMIT}

ENTRYPOINT ["dotnet", "MovieStick.Server.dll"]
