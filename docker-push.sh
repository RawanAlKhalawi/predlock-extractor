#!/bin/bash
docker build --no-cache -t rawanalkhalawi/predlock-extractor:v1.1 .
docker push rawanalkhalawi/predlock-extractor:v1.1
