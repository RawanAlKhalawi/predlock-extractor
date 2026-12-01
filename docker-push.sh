#!/bin/bash
docker build --no-cache -t rawanalkhalawi/predlock-extractor:v1.2 .
docker push rawanalkhalawi/predlock-extractor:v1.2
