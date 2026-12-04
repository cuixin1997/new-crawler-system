package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"net/http"
	"net/url"
	"os"
	"strings"
	"time"

	"github.com/gorilla/websocket"
)

const business = "ws_demo"

type message struct {
	Action   string
	Name     string
	Reason   string
	TaskID   int64
	RunCount int
	BizCode  string
	Params   json.RawMessage
}

func env(key, fallback string) string {
	if value := os.Getenv(key); value != "" {
		return value
	}
	return fallback
}

func login(api, user, password string) (string, error) {
	client := &http.Client{Timeout: 15 * time.Second}
	response, err := client.PostForm(strings.TrimRight(api, "/")+"/?s=Auth.Login", url.Values{
		"username": {user}, "password": {password},
	})
	if err != nil {
		return "", err
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK {
		return "", fmt.Errorf("登录 HTTP 状态 %d", response.StatusCode)
	}
	var reply struct {
		Ret  int
		Msg  string
		Data struct{ Token string }
	}
	if err := json.NewDecoder(response.Body).Decode(&reply); err != nil {
		return "", err
	}
	if reply.Ret != 200 || reply.Data.Token == "" {
		return "", fmt.Errorf("登录失败 (%d) %s", reply.Ret, reply.Msg)
	}
	return reply.Data.Token, nil
}

func runBusiness(task message) (string, error) {
	if task.BizCode != business {
		return "", errors.New("执行器不支持此业务")
	}
	var params struct{ Keyword string }
	if err := json.Unmarshal(task.Params, &params); err != nil || strings.TrimSpace(params.Keyword) == "" {
		return "", errors.New("keyword 必须是非空字符串")
	}
	// 在这里调用自己的采集函数，等结果保存完成后返回摘要。
	return fmt.Sprintf("已读取关键词「%.200s」", strings.TrimSpace(params.Keyword)), nil
}

func work() error {
	user, password := os.Getenv("CRAWLER_USER"), os.Getenv("CRAWLER_PASSWORD")
	if user == "" || password == "" {
		return errors.New("请设置 CRAWLER_USER 和 CRAWLER_PASSWORD")
	}
	token, err := login(env("CRAWLER_API", "http://127.0.0.1:8080"), user, password)
	if err != nil {
		return err
	}
	conn, _, err := websocket.DefaultDialer.Dial(env("CRAWLER_WS", "ws://127.0.0.1:8081"), nil)
	if err != nil {
		return err
	}
	defer conn.Close()
	device := env("CRAWLER_DEVICE", "go-ws-01")
	if err := conn.WriteJSON(map[string]any{
		"action": "hello", "token": token, "name": device, "types": []string{business},
	}); err != nil {
		return err
	}
	for {
		var task message
		if err := conn.ReadJSON(&task); err != nil {
			return err
		}
		switch task.Action {
		case "welcome":
			log.Printf("设备 %s 已登记，等待 %s", task.Name, business)
		case "bye":
			return fmt.Errorf("服务端拒绝连接：%s", task.Reason)
		case "run":
			if task.TaskID <= 0 || task.RunCount <= 0 {
				return errors.New("任务缺少有效的 taskId/runCount")
			}
			summary, runErr := runBusiness(task)
			status := "success"
			if runErr != nil {
				status, summary = "fail", runErr.Error()
			}
			if err := conn.WriteJSON(map[string]any{
				"action": "log", "taskId": task.TaskID, "runCount": task.RunCount, "lines": []string{summary},
			}); err != nil {
				return err
			}
			if err := conn.WriteJSON(map[string]any{
				"action": "status", "taskId": task.TaskID, "runCount": task.RunCount, "status": status, "message": summary,
			}); err != nil {
				return err
			}
			log.Printf("任务 %d 第 %d 轮已发送 %s", task.TaskID, task.RunCount, status)
		}
	}
}

func main() {
	if err := work(); err != nil {
		log.Fatal(err)
	}
}
