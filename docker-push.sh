#!/bin/bash
docker build --no-cache -t rawanalkhalawi/predlock-extractor:v1.3 .
docker push rawanalkhalawi/predlock-extractor:v1.3
