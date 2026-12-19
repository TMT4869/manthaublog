package handler

import (
	"io"
	"net/http"
	"strings"

	"media-service/processor"
	"media-service/publisher"
	"media-service/storage"

	"github.com/gin-gonic/gin"
	"github.com/google/uuid"
	"go.uber.org/zap"
)

var allowedMIME = map[string]string{
	"image/jpeg": ".jpg",
	"image/png":  ".png",
	"image/webp": ".webp",
	"image/gif":  ".gif",
}

type Handler struct {
	storage   storage.Storage
	publisher MediaPublisher
	logger    *zap.Logger
}

type MediaPublisher interface {
	PublishMediaProcess(publisher.MediaProcessEvent) error
}

func New(s storage.Storage, pub MediaPublisher, logger *zap.Logger) *Handler {
	return &Handler{storage: s, publisher: pub, logger: logger}
}

func (h *Handler) Upload(c *gin.Context) {
	userID := c.GetHeader("X-User-ID")

	file, header, err := c.Request.FormFile("file")
	if err != nil {
		c.JSON(400, gin.H{"error": "missing file"})
		return
	}
	defer file.Close()

	if header.Size > 10<<20 { // 10 MB
		c.JSON(400, gin.H{"error": "file too large"})
		return
	}

	// Detect MIME from content, not extension
	buf := make([]byte, 512)
	n, _ := file.Read(buf)
	mime := strings.TrimSpace(strings.Split(http.DetectContentType(buf[:n]), ";")[0])
	ext, ok := allowedMIME[mime]
	if !ok {
		c.JSON(400, gin.H{"error": "unsupported file type"})
		return
	}

	if _, err := file.Seek(0, io.SeekStart); err != nil {
		c.JSON(500, gin.H{"error": "upload failed"})
		return
	}

	filename := uuid.New().String() + ext
	if err := h.storage.Save(file, userID, filename, header.Size); err != nil {
		h.logger.Error("save file failed", zap.Error(err))
		c.JSON(500, gin.H{"error": "upload failed"})
		return
	}

	if err := h.publisher.PublishMediaProcess(publisher.MediaProcessEvent{
		UserID:   userID,
		Filename: filename,
		TraceID:  c.GetHeader("X-Trace-ID"),
	}); err != nil {
		h.logger.Warn("publish media.process failed", zap.Error(err))
	}

	c.JSON(200, gin.H{
		"url":      h.storage.PublicURL(userID, filename, "original"),
		"filename": filename,
	})
}

// Delete removes the original first and then every variant. The original's
// absence is what tells an in-flight worker job to stop and clean up, so it must
// go first. Every step is idempotent: repeating a delete after success, or after
// a partial failure, answers 200 and finishes the job. A real storage error
// answers 500 so the caller knows to retry.
func (h *Handler) Delete(c *gin.Context) {
	userID := c.GetHeader("X-User-ID")
	filename := c.Param("filename")
	if filename == "" || filename == "." || filename == ".." || strings.ContainsAny(filename, `/\`) {
		c.JSON(400, gin.H{"error": "invalid filename"})
		return
	}

	if err := h.storage.Delete(userID, filename); err != nil {
		h.logger.Error("delete original failed",
			zap.String("filename", filename),
			zap.Error(err),
		)
		c.JSON(500, gin.H{"error": "delete failed"})
		return
	}
	failed := false
	for _, v := range processor.VariantNames() {
		if err := h.storage.Delete(userID, processor.VariantFilename(v, filename)); err != nil {
			failed = true
			h.logger.Error("delete variant failed",
				zap.String("variant", v),
				zap.String("filename", filename),
				zap.Error(err),
			)
		}
	}
	if failed {
		c.JSON(500, gin.H{"error": "delete incomplete, retry"})
		return
	}

	c.JSON(200, gin.H{"deleted": filename})
}
